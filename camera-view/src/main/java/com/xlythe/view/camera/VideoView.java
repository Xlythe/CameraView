package com.xlythe.view.camera;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.stream.AudioPlayer;
import com.xlythe.view.camera.stream.VideoPlayer;

public class VideoView extends FrameLayout implements TextureView.SurfaceTextureListener {
    private static final String TAG = VideoView.class.getSimpleName();
    private static final boolean DEBUG = false;

    // ---------- General ----------

    /** Delivers player callbacks and view mutations on the UI thread. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    // The view we draw the video on to
    private TextureView mTextureView;
    // Whether to play a file (or a uri, which plays the same way) or a stream
    private InputType mInputType = InputType.UNKNOWN;
    // If true, the texture view is ready to be drawn on
    private boolean mIsAvailable;
    /** True while an already-cleaned texture is being replaced with a fresh preview surface. */
    private boolean mIsReplacingTextureView;
    // If true, we should be playing
    private boolean mIsPlaying;
    // An optional listener for when videos are paused/played
    @Nullable private EventListener mEventListener;
    // If true, the video should be mirrored
    private boolean mIsMirrored = false;
    // The last known video width.
    private int mVideoWidth;
    // The last known video height.
    private int mVideoHeight;
    // The last known video orientation.
    private int mVideoOrientation;
    // The last known info about the video being mirrored.
    private boolean mVideoMirrored;
    /**
     * Where the upright video is placed: where ImageView places a picture of its size for the
     * same scale type. It fills the view, cropped evenly, until told otherwise.
     */
    @NonNull
    private ImageView.ScaleType mScaleType = ImageView.ScaleType.CENTER_CROP;
    /** Hears whether a file or uri is ready to play. */
    @Nullable private PrepareListener mPrepareListener;
    /** Shows an HDR file as HDR, on the TextureView, where the display can. */
    private final HdrStreams mHdrStreams = new HdrStreams(this);
    /** The current file's hold on the window's HDR colour mode, or null while it is SDR. */
    @Nullable private HdrStreams.Hold mHdrHold;

    /** Whether the file now playing was prepared, so a later error is told from failing to open. */
    private boolean mPreparedFile;
    /**
     * Where the file is to show once it is prepared, in milliseconds from its start, asked for
     * with {@link #seekTo} before then; or {@link #NO_SEEK} to show its first frame.
     */
    private long mPendingSeekMs = NO_SEEK;
    /** The volume asked for with {@link #setVolume}, which unmuting goes back to. */
    private float mVolume = 1f;
    /** Whether M has silenced the sound. */
    private boolean mMuted;
    /**
     * Holds the media keys of headsets and remotes from the first play until the view is
     * detached, or null before then and below API 21. Typed loosely so that older releases never
     * load a class that names the API 21 session.
     */
    @Nullable private Object mPlaybackSession;
    /** Whether the view may hold the media keys at all; off for a camera's confirmation. */
    private boolean mPlaybackSessionEnabled = true;
    /** What the keys and the media session work. */
    private final PlaybackKeys.Player mPlaybackKeysPlayer = new PlaybackKeys.Player() {
        @Override
        public boolean isPlaying() {
            return VideoView.this.isPlaying();
        }

        @Override
        public boolean play() {
            return VideoView.this.play();
        }

        @Override
        public boolean pause() {
            return VideoView.this.pause();
        }

        @Override
        public void seekBy(int deltaMillis) {
            VideoView.this.seekBy(deltaMillis);
        }

        @Override
        public void toggleMute() {
            VideoView.this.toggleMute();
        }
    };

    /**
     * Whether the uri now playing is a live feed, over the network and with no end, which has no
     * first frame to seek to and plays only from now.
     */
    private boolean mLive;

    /**
     * The uri schemes the platform's player fetches over the network: a file or an HLS playlist
     * over HTTP, and RTSP, which most IP and security cameras speak.
     */
    private static final String[] NETWORK_SCHEMES = {"http", "https", "rtsp"};

    /**
     * The error MediaPlayer sends, as {@code what}, for a call made in a state that does not allow
     * it: the native status INVALID_OPERATION, which calls such as getDuration report as an error
     * event rather than an exception.
     */
    private static final int INVALID_OPERATION = -38;

    /** What {@link #mPendingSeekMs} holds while no seek waits for the file to be prepared. */
    private static final long NO_SEEK = -1;

    // ---------- File ----------

    // Controls video playback
    @Nullable private MediaPlayer mMediaPlayer;
    /**
     * Plays the uri in the platform player's place, where it is a feed media3 plays with a module
     * the app included, such as an HLS playlist or a DASH manifest; null otherwise.
     */
    @Nullable private FeedPlayer mFeedPlayer;
    /** The surface {@link #mFeedPlayer} draws into, released with it. */
    @Nullable private Surface mFeedSurface;
    /** Makes the player for a feed, or null where the platform's plays it; a test's own fakes. */
    @NonNull private FeedPlayer.Factory mFeedPlayerFactory = VideoView::createMedia3FeedPlayer;
    // The file of the video to play
    @Nullable private File mFile;
    // The uri of the video to play, such as one MediaStore handed back. Set instead of mFile.
    @Nullable private Uri mUri;
    // An optional listener for when videos have reached the end
    @Nullable private MediaPlayer.OnCompletionListener mOnCompletionListener;
    // If true, the video should loop
    private boolean mIsLooping = false;
    /**
     * Reads container metadata off the main thread.
     *
     * <p>Parsing a container blocks for as long as it takes to read its headers, which is long
     * enough to drop frames and, on a large or damaged file, long enough to be an ANR.</p>
     */
    @Nullable private ExecutorService mPrepareExecutor;
    /**
     * Invalidates work from an earlier prepare, so metadata for a file that has since been
     * replaced cannot configure the player.
     */
    private int mPrepareGeneration;
    /** Held open until the player is prepared, because MediaPlayer reads from it until then. */
    @Nullable private FileInputStream mPreparingInputStream;

    // ---------- Stream ----------

    // The stream to play
    @Nullable private VideoStream mVideoStream;
    // The latest prepared stream. Used to avoid a race condition where the texture is destroyed and cleans up the wrong stream.
    @Nullable private VideoStream mPreparedVideoStream;
    // Plays the audio half of the VideoStream
    @Nullable private AudioPlayer mAudioPlayer;
    // Plays the video half of the VideoStream
    @Nullable private VideoPlayer mVideoPlayer;
    /** True after the prepared stream audio channel reaches end-of-stream. */
    private boolean mAudioStreamEnded;
    /** True after the prepared stream video channel reaches end-of-stream. */
    private boolean mVideoStreamEnded;

    public VideoView(Context context) {
        this(context, null);
    }

    public VideoView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public VideoView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        init(context, attrs);
    }

    @RequiresApi(21)
    public VideoView(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        init(context, attrs);
    }

    private void init(Context context, @Nullable AttributeSet attrs) {
        // Focusable, so that a keyboard or a remote can reach the playback keys. Not in touch
        // mode, where it would take focus from the app's own fields.
        setFocusable(true);
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.VideoView, 0, 0);
            if (a.hasValue(R.styleable.VideoView_filePath)) {
                setFile(new File(a.getString(R.styleable.VideoView_filePath)));
            }
            a.recycle();
        }
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (changed) {
            if (mVideoWidth == 0 || mVideoHeight == 0) {
                // Ignore layout changed event. Video isn't prepared yet.
                return;
            }

            switch (mInputType) {
                case FILE:
                    transformPreview(mVideoWidth, mVideoHeight);
                    break;
                case STREAM:
                    transformPreview(mVideoWidth, mVideoHeight, mVideoOrientation, mVideoMirrored);
                    break;
                case UNKNOWN:
                    // ignored
                    break;
            }
        }
    }

    public MediaPlayer getMediaPlayer() {
        ensureMediaPlayer();
        return mMediaPlayer;
    }

    @Nullable
    public File getFile() {
        return mFile;
    }

    public void setFile(@Nullable File file) {
        if (Objects.equals(file, mFile) && mUri == null && mInputType == InputType.FILE) {
            return;
        }

        if (DEBUG) Log.d(TAG, "File set to " + file);
        if (mInputType == InputType.STREAM) {
            releaseStreamPlayback(true);
        } else {
            releaseMediaPlayer();
        }
        mFile = file;
        mUri = null;
        mVideoStream = null;
        mInputType = InputType.FILE;
        createTextureView();
        if (file != null && mIsAvailable) {
            prepare();
        }
    }

    /**
     * Plays a video by uri rather than by file, such as the content uri
     * {@link CameraView.OnVideoCapturedListener#onVideoSaved(Uri)} reports.
     *
     * <p>A uri can also be a feed over the network: an {@code http} or {@code https} file or
     * HLS playlist, or an {@code rtsp} camera, as far as the platform's player goes. Where the app
     * includes media3's {@code media3-exoplayer-hls} or {@code media3-exoplayer-dash}, an HLS
     * playlist ({@code .m3u8}) or a DASH manifest ({@code .mpd}) plays through media3 instead,
     * which the platform's player can't do for DASH at all. That needs the {@code INTERNET}
     * permission, and plain {@code http} needs cleartext traffic allowed too. A live feed plays
     * from now once {@link #play()} is called.</p>
     */
    public void setUri(@Nullable Uri uri) {
        if (Objects.equals(uri, mUri) && mFile == null && mInputType == InputType.FILE) {
            return;
        }

        if (DEBUG) Log.d(TAG, "Uri set to " + uri);
        if (mInputType == InputType.STREAM) {
            releaseStreamPlayback(true);
        } else {
            releaseMediaPlayer();
        }
        mUri = uri;
        mFile = null;
        mVideoStream = null;
        mInputType = InputType.FILE;
        createTextureView();
        if (uri != null && mIsAvailable) {
            prepare();
        }
    }

    @RequiresApi(18)
    public boolean hasStream() {
        return mVideoStream != null;
    }

    @Nullable
    @RequiresApi(18)
    public VideoStream getStream() {
        return mVideoStream;
    }

    @RequiresApi(18)
    public void setStream(VideoStream videoStream) {
        Objects.requireNonNull(videoStream, "VideoStream cannot be null");
        if (videoStream == mVideoStream && mInputType == InputType.STREAM) {
            return;
        }

        if (DEBUG) Log.d(TAG, "Stream set");
        if (mInputType == InputType.STREAM) {
            releaseStreamPlayback(true);
        } else {
            releaseMediaPlayer();
        }
        mVideoStream = videoStream;
        mFile = null;
        mUri = null;
        mInputType = InputType.STREAM;
        createTextureView();
        if (mIsAvailable) {
            prepare();
        }
        if (DEBUG) Log.d(TAG, "Stream ready");
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        if (DEBUG) Log.d(TAG, "Texture available");
        mIsAvailable = true;
        if (Build.VERSION.SDK_INT >= 18 && mInputType == InputType.STREAM
                && mPreparedVideoStream != null && mPreparedVideoStream == mVideoStream) {
            // Played before there was a surface, the stream is being read already, and its
            // player is waiting for somewhere to decode.
            giveStreamSurface(texture);
        } else if (mFile != null || mUri != null || mVideoStream != null) {
            if (DEBUG) Log.d(TAG, "Preparing file or stream");
            prepare();
        }
        if (DEBUG) Log.d(TAG, "onSurfaceTextureAvailable: " + mFile);
        if (DEBUG) Log.d(TAG, "onSurfaceTextureAvailable: " + mVideoStream);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {}

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {}

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        if (DEBUG) Log.d(TAG, "Texture destroyed");
        mIsAvailable = false;
        if (mIsReplacingTextureView) {
            return true;
        }
        setPlayingState(false);

        switch (mInputType) {
            case FILE:
                releaseMediaPlayer();
                break;
            case STREAM:
                releaseStreamPlayback(true);
                break;
            case UNKNOWN:
                break;
        }

        return true;
    }

    /**
     * MediaPlayer is null after being destroyed. Call this before any calls to MediaPlayer to
     * ensure it exists.
     */
    private void ensureMediaPlayer() {
        if (mMediaPlayer == null) {
            mMediaPlayer = new MediaPlayer();
        }

        mMediaPlayer.setOnCompletionListener(mediaPlayer -> {
            setPlayingState(false);
            if (mOnCompletionListener != null) {
                mOnCompletionListener.onCompletion(mediaPlayer);
            }
        });
    }

    public void setOnCompletionListener(MediaPlayer.OnCompletionListener listener) {
        mOnCompletionListener = listener;
    }

    public void setEventListener(EventListener listener) {
        mEventListener = listener;
    }

    /** Hears whether a file or uri the view was given is ready to play, or cannot be played. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public interface PrepareListener {
        /** The video is ready, showing its first frame. */
        @UiThread
        void onPrepared();

        /** The video cannot be played. */
        @UiThread
        void onPrepareFailed();
    }

    /** Hears whether each file or uri is ready to play. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public void setPrepareListener(@Nullable PrepareListener listener) {
        mPrepareListener = listener;
    }

    /**
     * Letterboxes the video inside the view, all of it showing, rather than filling the view and
     * cropping what overflows, which is the default.
     *
     * @deprecated Use {@link #setScaleType}: FIT_CENTER letterboxes and CENTER_CROP fills.
     */
    @Deprecated
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void setFitsInside(boolean fitsInside) {
        setScaleType(fitsInside ? ImageView.ScaleType.FIT_CENTER
                : ImageView.ScaleType.CENTER_CROP);
    }

    /**
     * Places the upright video where {@link ImageView} places a picture of its size for a scale
     * type, mirrored as asked. CENTER_CROP, filling the view, until told otherwise.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void setScaleType(@NonNull ImageView.ScaleType scaleType) {
        mScaleType = scaleType;
        if (mVideoWidth > 0 && mVideoHeight > 0) {
            transformPreview(mVideoWidth, mVideoHeight, mVideoOrientation, mVideoMirrored);
        }
    }

    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public ImageView.ScaleType getScaleType() {
        return mScaleType;
    }

    private void notifyPrepareFailed() {
        if (mPrepareListener != null) {
            mPrepareListener.onPrepareFailed();
        }
    }

    protected void prepare() {
        switch (mInputType) {
            case UNKNOWN:
                if (DEBUG) Log.d(TAG, "Oops");
                throw new IllegalStateException("Must set a file to stream before preparing");
            case FILE:
                if (DEBUG) Log.d(TAG, "Preparing file");
                prepareFile();
                break;
            case STREAM:
                if (DEBUG) Log.d(TAG, "Preparing stream");
                prepareStream();
                break;
        }
    }

    protected void prepareFile() {
        if (DEBUG) Log.d(TAG, "Preparing video");
        File file = mFile;
        Uri uri = mUri;
        SurfaceTexture surfaceTexture = mTextureView == null ? null : mTextureView.getSurfaceTexture();
        if ((file == null && uri == null) || surfaceTexture == null) {
            Log.w(TAG, "Cannot prepare video without a file and surface");
            return;
        }

        // Reading the container and preparing the decoder both block for as long as the file
        // takes to parse, so neither belongs on the thread drawing the UI. Read the metadata on a
        // worker, then configure the player and let it prepare asynchronously.
        int generation = ++mPrepareGeneration;
        if (file == null && isNetworkUri(uri)) {
            // A feed over the network has no container to read ahead of the player: the
            // retriever cannot open RTSP or a live playlist, and would hold the worker for as long
            // as the network takes. The player reports the size once it knows it.
            FeedPlayer feed = mFeedPlayerFactory.create(getContext(), uri);
            if (feed != null) {
                startFeed(feed, surfaceTexture, generation);
            } else {
                startPreparing(null, uri, surfaceTexture, VideoMetadata.UNKNOWN, generation);
            }
            return;
        }
        prepareExecutor().execute(() -> {
            VideoMetadata metadata = readMetadata(file, uri);
            mMainHandler.post(() -> {
                if (generation != mPrepareGeneration) {
                    if (DEBUG) Log.d(TAG, "Discarding metadata for a replaced video");
                    return;
                }
                if (metadata == null) {
                    setPlayingState(false);
                    notifyPrepareFailed();
                    return;
                }
                startPreparing(file, uri, surfaceTexture, metadata, generation);
            });
        });
    }

    /** Container dimensions, already corrected for the rotation recorded in the file. */
    private static final class VideoMetadata {
        /** What is known of a feed before the player has read it: nothing. */
        static final VideoMetadata UNKNOWN = new VideoMetadata(0, 0, false);

        /** The width the video shows at, upright. */
        final int width;
        /** The height the video shows at, upright. */
        final int height;
        /** Whether its brightness is encoded as HLG or PQ. */
        final boolean hdr;

        VideoMetadata(int width, int height, boolean hdr) {
            this.width = width;
            this.height = height;
            this.hdr = hdr;
        }
    }

    /** Reads the file's metadata, or the uri's when there is no file. */
    @Nullable
    private VideoMetadata readMetadata(@Nullable File file, @Nullable Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try (FileInputStream inputStream = file == null ? null : new FileInputStream(file)) {
            if (inputStream != null) {
                retriever.setDataSource(inputStream.getFD());
            } else {
                retriever.setDataSource(getContext(), uri);
            }
            int width = extractAsInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            int height = extractAsInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            int rotation = Build.VERSION.SDK_INT >= 17
                    ? extractAsInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    : 0;
            boolean hdr = isHdr(retriever);
            if (DEBUG) Log.d(TAG, String.format(
                    "Video metadata: width=%d, height=%d, rotation=%d, hdr=%b",
                    width, height, rotation, hdr));
            return rotation == 90 || rotation == 270
                    ? new VideoMetadata(height, width, hdr)
                    : new VideoMetadata(width, height, hdr);
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Failed to read video metadata from " + (file == null ? uri : file), e);
            return null;
        } finally {
            try {
                retriever.release();
            } catch (IOException e) {
                Log.w(TAG, "Failed to release video metadata retriever", e);
            }
        }
    }

    /**
     * Whether a video's brightness is encoded as HLG or PQ.
     *
     * <p>Only asked where it can change anything: before Android 14 a TextureView shows such a
     * video tone-mapped, whatever the window.</p>
     */
    @WorkerThread
    private boolean isHdr(@NonNull MediaMetadataRetriever retriever) {
        if (Build.VERSION.SDK_INT < HdrStreams.MIN_SDK) {
            return false;
        }
        return isHdrTransfer(extractAsInt(
                retriever, MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER));
    }

    private static boolean isHdrTransfer(int transfer) {
        return transfer == MediaFormat.COLOR_TRANSFER_ST2084
                || transfer == MediaFormat.COLOR_TRANSFER_HLG;
    }

    /** Holds the window in HDR colour mode for an HDR file, or lets go of it for an SDR one. */
    @UiThread
    private void holdHdr(boolean hdr) {
        if (!hdr) {
            releaseHdrHold();
        } else if (mHdrHold == null) {
            mHdrHold = mHdrStreams.hold();
        }
    }

    /** Prepares the player on the file, or on the uri when there is no file. */
    @UiThread
    private void startPreparing(@Nullable File file, @Nullable Uri uri,
            SurfaceTexture surfaceTexture, VideoMetadata metadata, int generation) {
        Object source = file == null ? uri : file;
        ensureMediaPlayer();
        transformPreview(metadata.width, metadata.height);
        holdHdr(metadata.hdr);
        mLive = false;

        closePreparingInputStream();
        Surface surface = new Surface(surfaceTexture);
        try {
            // Reset stops whatever played from any state; stop would complain of a new player.
            Objects.requireNonNull(mMediaPlayer).reset();

            if (file != null) {
                // MediaPlayer reads from the descriptor until it finishes preparing, so unlike
                // the synchronous path this stream cannot be closed when the call returns.
                FileInputStream inputStream = new FileInputStream(file);
                mPreparingInputStream = inputStream;
                mMediaPlayer.setDataSource(inputStream.getFD());
            } else {
                mMediaPlayer.setDataSource(getContext(), uri);
            }
            mMediaPlayer.setSurface(surface);
            if (Build.VERSION.SDK_INT >= 21) {
                mMediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build());
            } else {
                mMediaPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            mPreparedFile = false;
            if (metadata == VideoMetadata.UNKNOWN) {
                // A feed's size comes from the player, and can change as an adaptive stream
                // switches quality.
                mMediaPlayer.setOnVideoSizeChangedListener((mediaPlayer, width, height) -> {
                    if (generation == mPrepareGeneration && width > 0 && height > 0) {
                        transformPreview(width, height);
                    }
                });
            } else {
                mMediaPlayer.setOnVideoSizeChangedListener(null);
            }
            mMediaPlayer.setOnPreparedListener(mediaPlayer -> {
                mediaPlayer.setOnPreparedListener(null);
                closePreparingInputStream();
                if (generation != mPrepareGeneration) {
                    return;
                }
                mPreparedFile = true;
                mLive = isLive(uri, mediaPlayer);
                long pendingSeekMs = mPendingSeekMs;
                mPendingSeekMs = NO_SEEK;
                if (pendingSeekMs == NO_SEEK) {
                    seekToFirstFrame();
                } else {
                    showFrame(pendingSeekMs);
                }
                if (mIsPlaying) {
                    playFile();
                }
                if (mPrepareListener != null) {
                    mPrepareListener.onPrepared();
                }
            });
            mMediaPlayer.setOnErrorListener((mediaPlayer, what, extra) -> {
                if (what == INVALID_OPERATION) {
                    // A call made in the wrong state, such as asking a player that is still
                    // preparing for its duration, is reported here rather than thrown. It says
                    // nothing about the file.
                    Log.w(TAG, "The player for " + source + " was called in the wrong state");
                    return true;
                }
                Log.e(TAG, "Failed to prepare video " + source
                        + " (what=" + what + ", extra=" + extra + ")");
                closePreparingInputStream();
                setPlayingState(false);
                // Once prepared, only the decoder or the media server giving up fails the video:
                // a stream that cannot seek reports an error of its own, and plays on.
                if (!mPreparedFile || isFatal(what)) {
                    notifyPrepareFailed();
                }
                return true;
            });
            mMediaPlayer.prepareAsync();
        } catch (IllegalStateException | IOException e) {
            Log.e(TAG, "Failed to prepare video " + source, e);
            closePreparingInputStream();
            setPlayingState(false);
            notifyPrepareFailed();
        } finally {
            surface.release();
        }
    }

    /**
     * Plays a feed through a player of its own, which takes the platform player's place: the
     * same states, so play, pause, seeking and the listeners behave as they do for a file.
     */
    private void startFeed(@NonNull FeedPlayer feed, @NonNull SurfaceTexture surfaceTexture,
            int generation) {
        releaseFeedPlayer();
        transformPreview(0, 0);
        holdHdr(false);
        mLive = false;
        mPreparedFile = false;
        mFeedPlayer = feed;
        mFeedSurface = new Surface(surfaceTexture);
        feed.setVolume(mMuted ? 0f : mVolume);
        feed.setLooping(isLooping());
        feed.prepare(mFeedSurface, new FeedPlayer.Listener() {
            @Override
            public void onPrepared(boolean live) {
                if (generation != mPrepareGeneration || mFeedPlayer != feed) {
                    return;
                }
                mPreparedFile = true;
                mLive = live;
                long pendingSeekMs = mPendingSeekMs;
                mPendingSeekMs = NO_SEEK;
                if (pendingSeekMs != NO_SEEK) {
                    feed.seekTo(pendingSeekMs);
                }
                if (mIsPlaying) {
                    playFile();
                }
                if (mPrepareListener != null) {
                    mPrepareListener.onPrepared();
                }
            }

            @Override
            public void onVideoSizeChanged(int width, int height) {
                if (generation == mPrepareGeneration && mFeedPlayer == feed) {
                    transformPreview(width, height);
                }
            }

            @Override
            public void onError() {
                if (generation != mPrepareGeneration || mFeedPlayer != feed) {
                    return;
                }
                Log.e(TAG, "Failed to play the feed " + mUri);
                setPlayingState(false);
                notifyPrepareFailed();
            }

            @Override
            public void onCompletion() {
                if (generation != mPrepareGeneration || mFeedPlayer != feed) {
                    return;
                }
                setPlayingState(false);
                if (mOnCompletionListener != null) {
                    // The listener is the platform player's; a feed hands it one that never
                    // played, as a stream has none either.
                    ensureMediaPlayer();
                    mOnCompletionListener.onCompletion(mMediaPlayer);
                }
            }
        });
    }

    /**
     * The media3 player for a feed media3 plays with a module the app included, or null where
     * there is none, as in the core build, which has no media3. Reached by name, since the core
     * build leaves the class out.
     */
    @Nullable
    private static FeedPlayer createMedia3FeedPlayer(@NonNull Context context, @NonNull Uri uri) {
        try {
            return (FeedPlayer) Class.forName("com.xlythe.view.camera.Media3FeedPlayer")
                    .getDeclaredMethod("create", Context.class, Uri.class)
                    .invoke(null, context, uri);
        } catch (Exception | LinkageError absent) {
            // Not ReflectiveOperationException, which is API 19: a handler for a class the
            // platform lacks fails verification of all of VideoView.
            if (DEBUG) Log.d(TAG, "media3 is unavailable for feeds", absent);
            return null;
        }
    }

    /** Swaps the feed player factory, for tests that fake one. */
    @VisibleForTesting
    void setFeedPlayerFactory(@NonNull FeedPlayer.Factory factory) {
        mFeedPlayerFactory = factory;
    }

    /** Stops the feed player, if a feed has one, and lets go of its surface. */
    private void releaseFeedPlayer() {
        FeedPlayer feed = mFeedPlayer;
        Surface surface = mFeedSurface;
        mFeedPlayer = null;
        mFeedSurface = null;
        if (feed != null) {
            feed.release();
        }
        if (surface != null) {
            surface.release();
        }
    }

    /**
     * Whether a uri is fetched over the network, as a file, an HLS playlist, a DASH manifest or
     * an RTSP feed.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public static boolean isNetworkUri(@Nullable Uri uri) {
        String scheme = uri == null ? null : uri.getScheme();
        if (scheme == null) {
            return false;
        }
        for (String network : NETWORK_SCHEMES) {
            if (network.equalsIgnoreCase(scheme)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a prepared uri is a live feed: one over the network the player gives no duration,
     * as it does for an RTSP camera or a live HLS playlist.
     */
    private static boolean isLive(@Nullable Uri uri, @NonNull MediaPlayer player) {
        if (!isNetworkUri(uri)) {
            return false;
        }
        try {
            return player.getDuration() <= 0;
        } catch (IllegalStateException e) {
            return true;
        }
    }

    /** Whether a player's error means it cannot play what it was given. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public static boolean isFatal(int what) {
        return what == MediaPlayer.MEDIA_ERROR_UNKNOWN
                || what == MediaPlayer.MEDIA_ERROR_SERVER_DIED;
    }

    private void closePreparingInputStream() {
        FileInputStream inputStream = mPreparingInputStream;
        mPreparingInputStream = null;
        if (inputStream == null) {
            return;
        }
        try {
            inputStream.close();
        } catch (IOException e) {
            Log.w(TAG, "Failed to close the video input stream", e);
        }
    }

    private ExecutorService prepareExecutor() {
        if (mPrepareExecutor == null) {
            mPrepareExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "VideoView-Prepare");
                thread.setDaemon(true);
                return thread;
            });
        }
        return mPrepareExecutor;
    }

    protected void prepareStream() {
        if (DEBUG) Log.d(TAG, "Preparing stream");
        VideoStream videoStream = mVideoStream;
        if (videoStream == null) {
            throw new IllegalStateException("Cannot prepare a null stream");
        }
        if (Build.VERSION.SDK_INT < 18) {
            throw new RuntimeException("API not available");
        }

        mAudioStreamEnded = !videoStream.hasAudio();
        mVideoStreamEnded = !videoStream.hasVideo();
        if (videoStream.hasAudio()) {
            mAudioPlayer = new AudioPlayer(videoStream.getAudioInputStream());
            mAudioPlayer.setStreamEndListener(() -> mMainHandler.post(() ->
                    onStreamEnded(videoStream, true)));
        }

        if (videoStream.hasVideo()) {
            mVideoPlayer = new VideoPlayer(videoStream.getVideoInputStream());
            SurfaceTexture texture = mTextureView == null ? null : mTextureView.getSurfaceTexture();
            if (texture != null) {
                giveStreamSurface(texture);
            }
            mVideoPlayer.setStreamEndListener(() -> mMainHandler.post(() ->
                    onStreamEnded(videoStream, false)));
            mVideoPlayer.setOnMetadataAvailableListener((width, height, orientation, flipped) ->
                    mMainHandler.post(() -> {
                        if (mPreparedVideoStream == videoStream) {
                            transformPreview(width, height, orientation, flipped);
                        }
                    }));
        }

        mPreparedVideoStream = videoStream;
        if (mIsPlaying) {
            playStream();
        }
    }

    /** Gives the stream's video player the surface to decode onto, if it is waiting for one. */
    @RequiresApi(18)
    @UiThread
    private void giveStreamSurface(@NonNull SurfaceTexture texture) {
        VideoPlayer videoPlayer = mVideoPlayer;
        if (videoPlayer != null) {
            videoPlayer.setSurface(new Surface(texture));
        }
    }

    @RequiresApi(18)
    private void onStreamEnded(VideoStream videoStream, boolean audio) {
        if (mPreparedVideoStream != videoStream) {
            videoStream.close();
            return;
        }
        if (audio) {
            mAudioStreamEnded = true;
        } else {
            mVideoStreamEnded = true;
        }
        if (mAudioStreamEnded && mVideoStreamEnded) {
            setPlayingState(false);
            releaseStreamPlayback(true);
        }
    }

    private void releaseMediaPlayer() {
        releaseHdrHold();
        // Invalidate any prepare still in flight, so its metadata cannot configure a player that
        // has gone away, and drop the descriptor it was holding open.
        mPrepareGeneration++;
        closePreparingInputStream();
        // Whatever plays next is prepared first, from its start unless it is asked otherwise.
        mPreparedFile = false;
        mPendingSeekMs = NO_SEEK;
        releaseFeedPlayer();

        MediaPlayer mediaPlayer = mMediaPlayer;
        mMediaPlayer = null;
        if (mediaPlayer != null) {
            mediaPlayer.release();
        }
    }

    /** Lets the window out of HDR colour mode, once nothing else holds it there. */
    private void releaseHdrHold() {
        HdrStreams.Hold hold = mHdrHold;
        mHdrHold = null;
        if (hold != null) {
            hold.release();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        ExecutorService executor = mPrepareExecutor;
        mPrepareExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }

        // A view that is gone must not still be decoding. On a device the SurfaceTexture is
        // destroyed on the way out and that callback releases everything, but it is a callback
        // from the platform about a texture, not a statement about this view: a detach that does
        // not destroy the texture would leave a decoder running and audio playing from a view
        // nobody can see. Releasing here says it directly. The file is kept, so reattaching
        // prepares again.
        setPlayingState(false);
        if (Build.VERSION.SDK_INT >= 21 && mPlaybackSession != null) {
            ((PlaybackSession) mPlaybackSession).release();
        }
        mPlaybackSession = null;
        switch (mInputType) {
            case FILE:
                releaseMediaPlayer();
                break;
            case STREAM:
                releaseStreamPlayback(true);
                break;
            case UNKNOWN:
                break;
        }
        // The window outlives the view, and should not stay in HDR on its behalf.
        mHdrHold = null;
        mHdrStreams.reset();
        super.onDetachedFromWindow();
    }

    private void releaseStreamPlayback(boolean closeStream) {
        if (Build.VERSION.SDK_INT < 18) {
            // Streams need API 18, so there is never one to release below it.
            return;
        }
        AudioPlayer audioPlayer = mAudioPlayer;
        VideoPlayer videoPlayer = mVideoPlayer;
        VideoStream preparedStream = mPreparedVideoStream;
        VideoStream currentStream = mVideoStream;
        mAudioPlayer = null;
        mVideoPlayer = null;
        mPreparedVideoStream = null;
        if (audioPlayer != null) {
            audioPlayer.stop();
        }
        if (videoPlayer != null) {
            videoPlayer.stop();
        }
        if (closeStream) {
            if (preparedStream != null) {
                preparedStream.close();
            }
            if (currentStream != null && currentStream != preparedStream) {
                currentStream.close();
            }
            mVideoStream = null;
        }
        setPlayingState(false);
    }

    private int extractAsInt(MediaMetadataRetriever retriever, int key) {
        String metadata = retriever.extractMetadata(key);
        if (metadata == null) {
            return 0;
        }
        try {
            return Integer.parseInt(metadata);
        } catch (NumberFormatException e) {
            Log.w(TAG, "Invalid numeric video metadata: " + metadata, e);
            return 0;
        }
    }

    public void seekToFirstFrame() {
        if (DEBUG) Log.d(TAG, "seekToFirstFrame()");
        if (!mPreparedFile) {
            // Preparing shows the first frame itself, and the player cannot seek until then.
            return;
        }
        if (mLive) {
            // A live feed has only now: seeking fails, and the start before it would play the
            // feed while paused.
            return;
        }
        if (mFeedPlayer != null) {
            // Its player shows a frame wherever it is, paused or not.
            mFeedPlayer.seekTo(0);
            return;
        }
        showFrame(1);
    }

    /**
     * Shows a moment of the file or uri, from its start, such as where an editor's playhead is:
     * the frame at that moment from Android 8, and the sync frame before it on older versions. A
     * playing video plays on from there.
     *
     * <p>It can be asked as soon as the file is set. Asked before the file is prepared, the latest
     * moment asked for is kept and shown once it is, because the player cannot seek until then. A
     * stream, which plays live, cannot seek, and is left where it is.</p>
     */
    @UiThread
    public void seekTo(long time, @NonNull TimeUnit unit) {
        if (DEBUG) Log.d(TAG, "seekTo(" + time + " " + unit + ")");
        if (mInputType != InputType.FILE) {
            return;
        }
        long timeMs = Math.max(0, unit.toMillis(time));
        if (!mPreparedFile) {
            mPendingSeekMs = timeMs;
            return;
        }
        if (mFeedPlayer != null) {
            mFeedPlayer.seekTo(timeMs);
            return;
        }
        ensureMediaPlayer();
        try {
            seekPlayer(Objects.requireNonNull(mMediaPlayer), timeMs);
        } catch (IllegalStateException e) {
            if (DEBUG) e.printStackTrace();
        }
    }

    /**
     * Shows a prepared file's frame at a moment: started, so its surface is drawn, and paused
     * again once the seek lands unless the video is to play.
     */
    private void showFrame(long timeMs) {
        ensureMediaPlayer();
        try {
            Objects.requireNonNull(mMediaPlayer).setOnSeekCompleteListener(mediaPlayer -> {
                if (DEBUG) Log.d(TAG, "Seek completed");
                mediaPlayer.setOnSeekCompleteListener(null);
                if (!mIsPlaying) {
                    mediaPlayer.pause();
                }
            });
            mMediaPlayer.start();
            seekPlayer(mMediaPlayer, timeMs);
            mMediaPlayer.setLooping(isLooping());
        } catch (IllegalStateException e) {
            if (DEBUG) e.printStackTrace();
        }
    }

    /** Seeks a player to a moment: to its exact frame where the platform can. */
    private static void seekPlayer(@NonNull MediaPlayer player, long timeMs) {
        if (Build.VERSION.SDK_INT >= 26) {
            player.seekTo(timeMs, MediaPlayer.SEEK_CLOSEST);
        } else {
            player.seekTo((int) Math.min(Integer.MAX_VALUE, timeMs));
        }
    }

    public boolean play() {
        if (DEBUG) Log.d(TAG, "play()");

        switch (mInputType) {
            case FILE:
                return playFile();
            case STREAM:
                return playStream();
            default:
                return false;
        }
    }

    private boolean playFile() {
        if (!mPreparedFile) {
            // Started now, the player would report an error of its own ("start called in state
            // 4" on Android 9) that fails the file. Preparing starts a file that is playing.
            setPlayingState(true);
            return true;
        }
        if (mFeedPlayer != null) {
            mFeedPlayer.setLooping(isLooping());
            mFeedPlayer.play();
            setPlayingState(true);
            return true;
        }
        ensureMediaPlayer();

        try {
            Objects.requireNonNull(mMediaPlayer).start();
            mMediaPlayer.setLooping(isLooping());
            setPlayingState(true);
            return true;
        } catch (IllegalStateException e) {
            if (DEBUG) e.printStackTrace();
        }
        return false;
    }

    private boolean playStream() {
        if (DEBUG) Log.d(TAG, "Playing stream");
        if (mVideoStream != null && mPreparedVideoStream != mVideoStream) {
            // Nothing reads the stream until it is prepared, which waits for a surface, and a view
            // can go without one for good. Unread, the stream holds up whatever writes it, and a
            // transport such as a Nearby payload stops sending anything else. Prepared now, its
            // video player reads it all the same and holds what it can start from.
            prepare();
        }
        if (mAudioPlayer != null) {
            if (DEBUG) Log.d(TAG, "Playing audio stream");
            mAudioPlayer.start();
        }
        if (mVideoPlayer != null) {
            if (DEBUG) Log.d(TAG, "Playing video stream");
            if (Build.VERSION.SDK_INT <= 18) {
                throw new RuntimeException("API not available");
            }
            mVideoPlayer.start();
        }
        setPlayingState(true);
        return true;
    }

    public boolean pause() {
        if (DEBUG) Log.d(TAG, "pause()");

        switch (mInputType) {
            case FILE:
                return pauseFile();
            case STREAM:
                return pauseStream();
            default:
                return false;
        }
    }

    private boolean pauseFile() {
        if (!mPreparedFile) {
            // Nothing has started, and the player cannot pause until it is prepared.
            setPlayingState(false);
            return true;
        }
        if (mFeedPlayer != null) {
            mFeedPlayer.pause();
            setPlayingState(false);
            return true;
        }
        ensureMediaPlayer();

        try {
            Objects.requireNonNull(mMediaPlayer).pause();
            setPlayingState(false);
            return true;
        } catch (IllegalStateException e) {
            if (DEBUG) e.printStackTrace();
        }

        return false;
    }

    private boolean pauseStream() {
        if (mAudioPlayer != null) {
            mAudioPlayer.stop();
        }
        if (mVideoPlayer != null) {
            if (Build.VERSION.SDK_INT <= 18) {
                throw new RuntimeException("API not available");
            }
            mVideoPlayer.stop();
        }
        setPlayingState(false);
        return true;
    }

    public boolean isPlaying() {
        return mIsPlaying;
    }

    /**
     * Whether the file is prepared, so its player can be asked its position and length. Asked
     * before then, the player has no answer, and reports an error event that is ignored.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @UiThread
    public boolean isPrepared() {
        return mInputType == InputType.FILE && mPreparedFile;
    }

    /**
     * Where a prepared file or uri has reached, in milliseconds from its start, from whichever
     * player plays it; 0 before it is prepared and for a stream.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @UiThread
    public long getPositionMillis() {
        if (!isPrepared()) {
            return 0;
        }
        if (mFeedPlayer != null) {
            return mFeedPlayer.getPosition();
        }
        try {
            return mMediaPlayer == null ? 0 : Math.max(0, mMediaPlayer.getCurrentPosition());
        } catch (IllegalStateException notReady) {
            return 0;
        }
    }

    /**
     * How long a prepared file or uri is, in milliseconds, from whichever player plays it; 0
     * before it is prepared, for a live feed and for a stream.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @UiThread
    public long getDurationMillis() {
        if (!isPrepared()) {
            return 0;
        }
        if (mFeedPlayer != null) {
            return mFeedPlayer.getDuration();
        }
        try {
            return mMediaPlayer == null ? 0 : Math.max(0, mMediaPlayer.getDuration());
        } catch (IllegalStateException notReady) {
            return 0;
        }
    }

    /**
     * The width a file or uri shows at, upright, once it's prepared: its stored width, or its
     * height where it says to turn a quarter turn; 0 before then and for a stream.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @UiThread
    public int getVideoWidth() {
        return isPrepared() ? mVideoWidth : 0;
    }

    /** The height a prepared file or uri shows at, upright, as {@link #getVideoWidth()}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @UiThread
    public int getVideoHeight() {
        return isPrepared() ? mVideoHeight : 0;
    }

    private void setPlayingState(boolean state) {
        if (mIsPlaying != state) {
            mIsPlaying = state;
            updatePlaybackSession();
            if (mEventListener != null) {
                if (mIsPlaying) {
                    mEventListener.onPlay();
                } else {
                    mEventListener.onPause();
                }
            }
        }
    }

    public void setShouldMirror(boolean mirror) {
        mIsMirrored = mirror;
    }

    public boolean isMirrored() {
        return mIsMirrored;
    }

    public void setShouldLoop(boolean loop) {
        mIsLooping = loop;
        if (mFeedPlayer != null) {
            mFeedPlayer.setLooping(loop);
        }
    }

    public boolean isLooping() {
        return mIsLooping;
    }

    /** Whether the file is shown as HDR, with the window in HDR colour mode, for tests. */
    @VisibleForTesting
    boolean isShowingHdr() {
        return mHdrHold != null && mHdrStreams.isShowing();
    }

    public void setVolume(float volume) {
        ensureMediaPlayer();
        float clampedVolume = Math.max(0f, Math.min(volume, 1f));
        mVolume = clampedVolume;
        float applied = mMuted ? 0f : clampedVolume;
        Objects.requireNonNull(mMediaPlayer).setVolume(applied, applied);
        if (mFeedPlayer != null) {
            mFeedPlayer.setVolume(applied);
        }
    }

    /**
     * Answers the playback keys while the view has focus: Space or K plays and pauses, J and L
     * skip ten seconds back and forward, the left and right arrows five, M mutes, and the media
     * keys do what they say. A stream can only be played and paused. Headsets and remotes reach
     * the view through a media session from its first play, focused or not.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return PlaybackKeys.onKeyDown(keyCode, event, mPlaybackKeysPlayer)
                || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        return PlaybackKeys.onKeyUp(keyCode) || super.onKeyUp(keyCode, event);
    }

    /** Moves the playhead of a prepared file, within the file. A stream cannot seek. */
    private void seekBy(int deltaMillis) {
        FeedPlayer feed = mFeedPlayer;
        if (isPrepared() && feed != null) {
            long duration = feed.getDuration();
            long target = Math.max(0, feed.getPosition() + deltaMillis);
            feed.seekTo(duration > 0 ? Math.min(target, duration) : target);
            return;
        }
        MediaPlayer player = mMediaPlayer;
        if (!isPrepared() || player == null) {
            return;
        }
        try {
            int duration = player.getDuration();
            int target = Math.max(0, player.getCurrentPosition() + deltaMillis);
            player.seekTo(duration > 0 ? Math.min(target, duration) : target);
        } catch (IllegalStateException e) {
            if (DEBUG) e.printStackTrace();
        }
    }

    /** Silences the sound, or puts back the volume it had. */
    private void toggleMute() {
        mMuted = !mMuted;
        if (mFeedPlayer != null) {
            mFeedPlayer.setVolume(mMuted ? 0f : mVolume);
        }
        MediaPlayer player = mMediaPlayer;
        if (player != null) {
            float applied = mMuted ? 0f : mVolume;
            try {
                player.setVolume(applied, applied);
            } catch (IllegalStateException e) {
                if (DEBUG) e.printStackTrace();
            }
        }
    }

    /** Whether M has silenced the sound, for a test to read. */
    @VisibleForTesting
    boolean isMuted() {
        return mMuted;
    }

    /** Tells the media session whether a file plays, making one at the first play. */
    private void updatePlaybackSession() {
        if (Build.VERSION.SDK_INT < 21 || mInputType != InputType.FILE
                || !mPlaybackSessionEnabled) {
            return;
        }
        if (mPlaybackSession == null) {
            if (!mIsPlaying || !isAttachedToWindow()) {
                return;
            }
            mPlaybackSession = PlaybackSession.create(getContext(), mPlaybackKeysPlayer);
        }
        if (mPlaybackSession != null) {
            ((PlaybackSession) mPlaybackSession).setPlaying(mIsPlaying);
        }
    }

    /**
     * Lets the view hold the media keys while it plays, or not. A camera showing a recording for
     * confirmation is not a media player, and the headset's button is still its shutter.
     */
    void setPlaybackSessionEnabled(boolean enabled) {
        mPlaybackSessionEnabled = enabled;
    }

    /** The media session holding the media keys, or null before the first play. */
    @VisibleForTesting
    @Nullable
    @RequiresApi(21)
    PlaybackSession getPlaybackSession() {
        return (PlaybackSession) mPlaybackSession;
    }

    private void createTextureView() {
        // Destroy the TextureView we used for the previous round of video activity. This is
        // because the TextureView will continue to show a bitmap of the old view until the video
        // is able to draw to it again. We'd rather clear the TextureView, but since there's no such
        // way, we destroy it instead.
        if (mTextureView != null) {
            mIsReplacingTextureView = true;
            try {
                removeView(mTextureView);
            } finally {
                mIsReplacingTextureView = false;
            }
        }
        mIsAvailable = false;
        addView(mTextureView = new TextureView(getContext()), 0);
        mTextureView.setSurfaceTextureListener(this);
        layOutTextureView();
    }

    /**
     * Gives the new TextureView now the bounds that the next layout pass would give it.
     *
     * <p>A TextureView makes its surface when it is first drawn with a size, and it has no size
     * until a layout pass reaches it. A parent can hold that pass back. MotionLayout drops every
     * layout request made during a transition, and the views in between keep theirs pending, so
     * later requests from below stop short of it as well. A TextureView added then would stay
     * empty, with no surface, until something else laid the parent out.</p>
     */
    @UiThread
    private void layOutTextureView() {
        int left = getPaddingLeft();
        int top = getPaddingTop();
        int width = getWidth() - left - getPaddingRight();
        int height = getHeight() - top - getPaddingBottom();
        if (width <= 0 || height <= 0) {
            // The view itself is not laid out yet, and the pass that lays it out sizes this too.
            return;
        }
        mTextureView.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        mTextureView.layout(left, top, left + width, top + height);
    }

    private void onTap() {
        if (isPlaying()) {
            pause();
        } else {
            play();
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mInputType == InputType.STREAM) {
            return super.onTouchEvent(event);
        }

        if (!super.onTouchEvent(event)) {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    setPressed(true);
                    break;
                case MotionEvent.ACTION_CANCEL:
                    setPressed(false);
                    break;
                case MotionEvent.ACTION_UP:
                    onTap();
                    setPressed(false);
                    break;
            }
        }
        return true;
    }

    void transformPreview(int videoWidth, int videoHeight) {
        transformPreview(videoWidth, videoHeight, 0 /* orientation */, false /* flipped */);
    }

    /**
     * Places the video in the view upright, by the scale type.
     *
     * <p>It is turned upright by the same arithmetic every camera preview in this library goes
     * through, rather than a second copy of it: this method used to hand-roll the scale, the
     * translation and the rotation, down to a one-pixel correction for the difference between 90
     * and 270 degrees, and it got a different answer from the previews it sat next to.</p>
     *
     * @param cameraOrientation how far the video has to be rotated to be upright
     * @param flipped whether the video was recorded mirrored, as a front camera records it
     */
    void transformPreview(
            int videoWidth, int videoHeight, int cameraOrientation, boolean flipped) {
        mVideoWidth = videoWidth;
        mVideoHeight = videoHeight;
        mVideoOrientation = cameraOrientation;
        mVideoMirrored = flipped;

        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (videoWidth <= 0 || videoHeight <= 0 || viewWidth <= 0 || viewHeight <= 0
                || mTextureView == null) {
            return;
        }

        // Asking for a mirrored view of a mirrored recording shows it the way round it was
        // taken, so the two cancel.
        boolean mirrored = flipped != isMirrored();
        RectF whole = new RectF(0f, 0f, videoWidth, videoHeight);
        int rotation = TransformMath.within360(cameraOrientation);
        mTextureView.setTransform(TransformMath.asTextureTransform(
                TransformMath.place(whole, rotation, mirrored, viewWidth, viewHeight, mScaleType),
                videoWidth, videoHeight, viewWidth, viewHeight));
    }

    /**
     * @return One of 0, 90, 180, 270.
     */
    protected int getDisplayRotation() {
        Display display;
        if (Build.VERSION.SDK_INT >= 17) {
            display = getDisplay();
        } else {
            display = ((WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        }

        // Null when the View is detached. If we were in the middle of a background operation,
        // better to not NPE. When the background operation finishes, it'll realize that the camera
        // was closed.
        if (display == null) {
            return 0;
        }

        int displayRotation = display.getRotation();
        switch (displayRotation) {
            case Surface.ROTATION_0:
                displayRotation = 0;
                break;
            case Surface.ROTATION_90:
                displayRotation = 90;
                break;
            case Surface.ROTATION_180:
                displayRotation = 180;
                break;
            case Surface.ROTATION_270:
                displayRotation = 270;
                break;
        }
        return displayRotation;
    }

    public interface EventListener {
        void onPlay();
        void onPause();
    }

    private enum InputType {
        UNKNOWN, FILE, STREAM
    }
}
