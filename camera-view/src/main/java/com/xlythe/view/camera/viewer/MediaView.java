package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.Drawable;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.AttributeSet;
import android.util.Log;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.ColorInt;
import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.Px;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.HdrColorMode;
import com.xlythe.view.camera.PlaybackKeys;
import com.xlythe.view.camera.PlaybackSession;
import com.xlythe.view.camera.R;
import com.xlythe.view.camera.TransformMath;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextSelectionView;
import com.xlythe.view.camera.text.TranslatedText;
import com.xlythe.view.camera.text.TranslatedTextView;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Shows any picture, video or sound file the way it is meant to be seen, like
 * {@link android.widget.VideoView} for everything. It works out what the file is, once and off
 * the main thread, from its contents rather than its name:
 *
 * <ul>
 *   <li>a picture of any size, a DNG included, to pinch and pan;</li>
 *   <li>a panorama to pan along, and a photo sphere to look around, told apart by how much of
 *       the sphere their photo sphere metadata covers, or a picture far wider than it is tall
 *       taken for a panorama when it has none;</li>
 *   <li>a video, which a tap plays and pauses;</li>
 *   <li>a motion photo, whose clip plays while it is held;</li>
 *   <li>a 360° video, to look around while it plays;</li>
 *   <li>sound, showing its cover picture if it has one, which a tap plays and pauses;</li>
 *   <li>an animated GIF, WebP or PNG, which plays as soon as it shows and a tap pauses.</li>
 * </ul>
 *
 * <p>A file it cannot show, it reports to {@link MediaListener#onMediaFailed()} and shows an
 * error placeholder in place of. That includes a video this device has no decoder for, which
 * would otherwise play its sound over nothing, and one whose decoder gives up while it plays.</p>
 *
 * <p>HDR pictures and videos show in HDR on a display that can, with the window in HDR colour
 * mode while they do; it goes back once nothing in the window shows HDR. Whether something is
 * HDR is the file's to say and the display's to show. A video whose frames are HLG or PQ is drawn
 * in HDR, a 360&deg; one included where the device can draw it so; see {@link PhotosphereView}.</p>
 *
 * <h2>What each release shows</h2>
 * <ul>
 *   <li>JPEG, PNG, WebP, GIF and BMP pictures, animated GIFs and animated PNGs, on every
 *       release; before Android 9 an animated GIF plays through the library's own decoder, a
 *       frame at a time.</li>
 *   <li>HEIF and HEIC pictures, and animated WebP and HEIF sequences, from Android 9. Before it,
 *       an animated WebP shows as a still only where the platform decodes its first frame, which
 *       Android 5 does not.</li>
 *   <li>AVIF pictures, still and animated, from Android 12.</li>
 *   <li>DNG from Android 7.0. Before it, and on every release for a camera's other raw formats
 *       (CR2, CR3, NEF, ARW, RAF, ORF and RW2), the largest JPEG the camera embedded in the file
 *       is shown instead; some cameras embed one smaller than the photo, and a raw with none
 *       fails.</li>
 *   <li>Gain maps in HDR from Android 14. Before it, an Ultra HDR picture shows as an ordinary
 *       one.</li>
 *   <li>Pictures that are HDR without a gain map - a 10-bit HEIF or AVIF in HLG or PQ, or a PNG
 *       whose cICP chunk names one - in HDR from Android 14. Before it they are tone-mapped.</li>
 *   <li>HLG and PQ videos in HDR from Android 14, on a display that can show HDR. Before it
 *       they are tone-mapped.</li>
 *   <li>Videos and sound in whichever codecs the device decodes. From Android 4.1 a video's
 *       format, profile and level are checked against the device's decoders before it plays,
 *       and one none of them takes fails. Android 4.0 lists no decoders, so there a video fails
 *       when its decoder gives up on it. The decoders Android 5.1 and older come with take
 *       H.264's Baseline profile and not its High, which most cameras record in; phones of those
 *       years often decode High in hardware. QuickTime movies that open without a file
 *       type, as older ones and some Live Photos do, play from a copy the platform recognises,
 *       kept in the app's cache.</li>
 *   <li>TIFF, JPEG XL and AVI files fail on every release so far.</li>
 * </ul>
 *
 * <h2>Look</h2>
 * <p>The only things it draws itself are a thin line along its bottom edge that shows how far a
 * video or recording has played, in the theme's {@code colorControlActivated}; an icon for
 * sound with no cover; and an icon of a struck-out picture for a file it cannot show. Both
 * icons are in {@code colorControlNormal}. Each can be restyled, replaced or turned off through
 * the {@code MediaView} attributes or the setters, as can tapping, holding and HDR. It draws no
 * text; give it a content description of your own.</p>
 */
public class MediaView extends FrameLayout {
    /** What a file is shown as. */
    @IntDef({UNKNOWN, PICTURE, PANORAMA, PHOTOSPHERE, VIDEO, MOTION_PHOTO, SPHERICAL_VIDEO,
            AUDIO, ANIMATION})
    @Retention(RetentionPolicy.SOURCE)
    public @interface MediaType {}

    /** What playback last did, as the listener heard it. */
    @IntDef({PLAYBACK_NONE, PLAYBACK_STARTED, PLAYBACK_PAUSED, PLAYBACK_ENDED})
    @Retention(RetentionPolicy.SOURCE)
    private @interface Playback {}

    /** Nothing has played since the file showed. */
    private static final int PLAYBACK_NONE = 0;
    /** It plays. */
    private static final int PLAYBACK_STARTED = 1;
    /** It stopped before its end. */
    private static final int PLAYBACK_PAUSED = 2;
    /** It played to its end. */
    private static final int PLAYBACK_ENDED = 3;

    /** Not known yet, or, to {@link #setMediaType}, whatever the file was found to be. */
    public static final int UNKNOWN = 0;
    /** A picture to zoom into. */
    public static final int PICTURE = 1;
    /** A panorama to pan along. */
    public static final int PANORAMA = 2;
    /** A photo sphere to look around from the inside. */
    public static final int PHOTOSPHERE = 3;
    /** A video. */
    public static final int VIDEO = 4;
    /** A still with a short clip that plays while it is held. */
    public static final int MOTION_PHOTO = 5;
    /** A 360° video to look around. */
    public static final int SPHERICAL_VIDEO = 6;
    /** Sound, shown as its cover picture. */
    public static final int AUDIO = 7;
    /** An animated picture, which loops. */
    public static final int ANIMATION = 8;

    /** The progress line's thickness when no style sets it, in dp. */
    private static final float DEFAULT_PROGRESS_DP = 2;

    /** How large the library's icons are drawn, as a fraction of the view's shorter side. */
    private static final float PLACEHOLDER_FRACTION = 0.25f;

    /** What {@code android:scaleType}'s values stand for, in order, as ImageView reads them. */
    private static final ImageView.ScaleType[] SCALE_TYPES = {
            ImageView.ScaleType.MATRIX,
            ImageView.ScaleType.FIT_XY,
            ImageView.ScaleType.FIT_START,
            ImageView.ScaleType.FIT_CENTER,
            ImageView.ScaleType.FIT_END,
            ImageView.ScaleType.CENTER,
            ImageView.ScaleType.CENTER_CROP,
            ImageView.ScaleType.CENTER_INSIDE,
    };

    /** Posts the worker's results back to the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** Works out what files are, and opens them to play, off the main thread. */
    private Executor mExecutor = new ThreadPoolExecutor(
            0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());

    /**
     * Decodes animations, each on a thread of its own, so a decode a platform decoder stalls on
     * holds nothing else up.
     */
    private Executor mAnimationExecutor = Executors.newCachedThreadPool();

    /** Taps and holds. */
    private final GestureDetector mGestures;

    /** Draws the progress line. */
    private final Paint mProgressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The progress line's thickness. */
    @Px
    private int mProgressHeight;

    /** Whether the progress line shows. */
    private boolean mProgressVisible = true;

    /** Whether a tap plays and pauses. */
    private boolean mTapToPlay = true;

    /** Whether holding a motion photo plays its clip. */
    private boolean mHoldToPlay = true;

    /** Whether turning the phone looks around a sphere. */
    private boolean mGyroscopeEnabled;

    /** How pictures and videos are placed, as ImageView places a picture for the same type. */
    @NonNull
    private ImageView.ScaleType mScaleType = ImageView.ScaleType.FIT_CENTER;

    /** Whether a video starts again from the beginning when it ends. */
    private boolean mLooping;

    /** How loud videos and sound play, from 0 to 1. */
    private float mVolume = 1f;

    /** What stands for sound with no cover, or null for nothing. */
    @Nullable
    private Drawable mAudioPlaceholder;

    /** What shows in place of a file that cannot be shown, or null for nothing. */
    @Nullable
    private Drawable mErrorPlaceholder;

    /** Whether the file failed, so the error placeholder shows. */
    private boolean mFailed;

    /** Hears whether each file showed. */
    @Nullable
    private MediaListener mListener;

    /** The file asked for. */
    @Nullable
    private ImageLocation mLocation;

    /** Counts the files asked for, so a late answer about an earlier one is ignored. */
    private int mGeneration;

    /** What the file was found to be, once known. */
    @Nullable
    private MediaDetector.Detection mDetection;

    /** What the file is to be shown as instead of what it was found to be, or UNKNOWN. */
    @MediaType
    private int mOverride = UNKNOWN;

    /** What the file is shown as now. */
    @MediaType
    private int mType = UNKNOWN;

    /** Whether the current file has been reported, one way or the other. */
    private boolean mReported;

    /** What the listener last heard playback do for the current file. */
    @Playback
    private int mPlayback = PLAYBACK_NONE;

    /** Whether what shows started playing before it was reported loaded, to say so once it is. */
    private boolean mStartHeld;

    /**
     * Reports a video's pause a turn of the main thread late, or null: a video that reaches its
     * end pauses just before it completes, and its end is reported instead.
     */
    @Nullable
    private Runnable mVideoPause;

    /** The view showing the file, or null. */
    @Nullable
    private View mContent;

    /** Plays sound, a motion photo's clip and a 360° video. */
    @Nullable
    private MediaPlayer mPlayer;

    /** Whether the player is ready. */
    private boolean mPlayerPrepared;

    /** Whether M has silenced the player. */
    private boolean mMuted;

    /**
     * Holds the media keys of headsets and remotes from a recording's first play until the view
     * lets go of it, or null before then and below API 21. Typed loosely so that older releases
     * never load a class that names the API 21 session.
     */
    @Nullable
    private Object mPlaybackSession;

    /** Whether a recording playing here takes the media keys, as it does unless told not to. */
    private boolean mPlaybackSessionEnabled = true;

    /** What the keys and the media session work for sound and 360° video. */
    private final PlaybackKeys.Player mPlayerKeys = new PlaybackKeys.Player() {
        @Override
        public boolean isPlaying() {
            return MediaView.this.isPlaying();
        }

        @Override
        public boolean play() {
            return MediaView.this.play();
        }

        @Override
        public boolean pause() {
            return MediaView.this.pause();
        }

        @Override
        public void seekBy(int deltaMillis) {
            MediaPlayer player = mPlayer;
            if (player == null || !mPlayerPrepared) {
                return;
            }
            int target = Math.max(0, player.getCurrentPosition() + deltaMillis);
            player.seekTo(mDuration > 0 ? Math.min(target, mDuration) : target);
            updateProgress();
        }

        @Override
        public void toggleMute() {
            mMuted = !mMuted;
            MediaPlayer player = mPlayer;
            if (player != null) {
                float volume = mMuted ? 0f : 1f;
                player.setVolume(volume, volume);
            }
        }
    };

    /** Where a motion photo's clip is drawn while it plays. */
    @Nullable
    private TextureView mClipView;

    /** The clip's upright width and height, once read off the main thread; null until then. */
    @Nullable
    private int[] mClipSize;

    /** Whether a held motion photo is playing its clip. */
    private boolean mHolding;

    /** Text the user can select in the picture, in its upright pixels, or null. */
    @Nullable
    private RecognizedText mRecognizedText;

    /** Text drawn in place of what the picture says, in its upright pixels, or null. */
    @Nullable
    private TranslatedText mTranslatedText;

    /** Lets the user select the picture's text, while it shows a picture with some. */
    @Nullable
    private TextSelectionView mTextSelection;

    /** Draws the translated text over the picture, while it shows a picture with some. */
    @Nullable
    private TranslatedTextView mTranslation;

    /** Whether the touch under way is the text selection's rather than the picture's. */
    private boolean mTouchOnSelection;

    /** Whether the rest of the touch under way goes nowhere, once a long press selected a word. */
    private boolean mSwallowingTouch;

    /** Reused to map the picture's upright pixels into this view. */
    private final Matrix mPictureToView = new Matrix();

    /** Whether the window is held in HDR colour mode. */
    @Nullable
    private Window mHdrWindow;

    /** Whether the view is attached. */
    private boolean mAttached;

    /** The playback position and length last read, for the progress line, in ms. */
    private int mPosition;

    /** The length of what plays, in ms, or 0 when unknown. */
    private int mDuration;

    /** Redraws the progress line while something plays. */
    private final Runnable mProgressStep = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            if (isPlaying()) {
                ViewCompat.postOnAnimation(MediaView.this, this);
            }
        }
    };

    public MediaView(@NonNull Context context) {
        this(context, null);
    }

    public MediaView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public MediaView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setWillNotDraw(false);
        // Focusable, so that a keyboard or a remote can reach the playback keys. Not in touch
        // mode, where it would take focus from the app's own fields.
        setFocusable(true);
        mGestures = new GestureDetector(context, new Gestures());
        mProgressHeight = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                DEFAULT_PROGRESS_DP, getResources().getDisplayMetrics()));
        mProgressPaint.setColor(themeColor(context, android.R.attr.colorControlActivated,
                themeColor(context, android.R.attr.colorAccent, 0xFFFFFFFF)));
        int iconColor = themeColor(context, android.R.attr.colorControlNormal, 0xB3FFFFFF);
        mAudioPlaceholder = new NoteDrawable(iconColor);
        mErrorPlaceholder = new ErrorDrawable(iconColor);
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.MediaView,
                    defStyleAttr, 0);
            try {
                mOverride = a.getInt(R.styleable.MediaView_mediaType, UNKNOWN);
                mTapToPlay = a.getBoolean(R.styleable.MediaView_tapToPlay, true);
                mHoldToPlay = a.getBoolean(R.styleable.MediaView_holdToPlay, true);
                mProgressVisible = a.getBoolean(R.styleable.MediaView_mediaProgressVisible,
                        true);
                mGyroscopeEnabled = a.getBoolean(R.styleable.MediaView_gyroscopeEnabled, false);
                mLooping = a.getBoolean(R.styleable.MediaView_mediaLooping, false);
                mVolume = Math.max(0f, Math.min(1f,
                        a.getFloat(R.styleable.MediaView_mediaVolume, 1f)));
                int scaleType = a.getInt(R.styleable.MediaView_android_scaleType, -1);
                if (scaleType >= 0 && scaleType < SCALE_TYPES.length) {
                    setScaleType(SCALE_TYPES[scaleType]);
                }
                mProgressHeight = a.getDimensionPixelSize(
                        R.styleable.MediaView_mediaProgressHeight, mProgressHeight);
                mProgressPaint.setColor(a.getColor(R.styleable.MediaView_mediaProgressColor,
                        mProgressPaint.getColor()));
                mAudioPlaceholder = placeholder(context, a, attrs,
                        R.styleable.MediaView_audioPlaceholder, R.attr.audioPlaceholder,
                        mAudioPlaceholder);
                mErrorPlaceholder = placeholder(context, a, attrs,
                        R.styleable.MediaView_errorPlaceholder, R.attr.errorPlaceholder,
                        mErrorPlaceholder);
            } finally {
                a.recycle();
            }
        }
    }

    /**
     * A placeholder set by an attribute: its drawable, null where it is {@code @null}, or the
     * library's own where it is not set. A layout's {@code @null} reads back from the typed
     * array as if it were not set at all, so the layout's own attributes are looked at too.
     */
    @Nullable
    private static Drawable placeholder(@NonNull Context context, @NonNull TypedArray array,
            @NonNull AttributeSet attrs, int index, int attribute, @Nullable Drawable library) {
        boolean set = array.hasValue(index);
        for (int i = 0; !set && i < attrs.getAttributeCount(); i++) {
            set = attrs.getAttributeNameResource(i) == attribute;
        }
        if (!set) {
            return library;
        }
        int id = array.getResourceId(index, 0);
        return id == 0 ? null : ContextCompat.getDrawable(context, id);
    }

    /** A colour from the theme, or the fallback if the theme has none. */
    @ColorInt
    private static int themeColor(@NonNull Context context, int attribute, @ColorInt int fallback) {
        // Through the theme's own attributes, which resolve a colour resource on every release.
        TypedArray array = context.obtainStyledAttributes(new int[] {attribute});
        try {
            return array.getColor(0, fallback);
        } catch (RuntimeException notAColor) {
            return fallback;
        } finally {
            array.recycle();
        }
    }

    // ---------- What to show ----------

    /** Shows a file, or nothing for null. */
    @MainThread
    public void setFile(@Nullable File file) {
        load(file == null ? null : ImageLocation.of(file));
    }

    /**
     * Shows a file behind a Uri, such as one in the gallery.
     *
     * <p>A uri over the network, {@code rtsp}, {@code http} or {@code https}, is played as a video
     * feed: an IP camera, an HLS playlist or a DASH manifest, as {@link VideoView#setUri} plays
     * them. A feed can't be read ahead to tell what it is, so a picture over the network isn't
     * shown.</p>
     */
    @MainThread
    public void setUri(@Nullable Uri uri) {
        load(uri == null ? null : ImageLocation.of(uri));
    }

    /**
     * Lets the user select and copy text in the picture shown, as a {@link TextSelectionView}
     * does, wherever it is zoomed and panned to: long-press a word, drag the handles, and copy
     * from the platform's toolbar. Give the text in the picture's own pixels, the right way up
     * and at its full size, as {@link com.xlythe.view.camera.text.TextRecognizer#recognize}
     * gives it for the picture decoded that way. Pictures and motion photos only; it is
     * forgotten when another file is shown.
     *
     * @param text the text, or null for none
     */
    @MainThread
    public void setRecognizedText(@Nullable RecognizedText text) {
        mRecognizedText = text;
        layTextOver();
    }

    /**
     * Draws text in place of what the picture says, a translation say, wherever it is zoomed
     * and panned to. Give it in the picture's own pixels, as for
     * {@link #setRecognizedText}. Pictures and motion photos only; it is forgotten when another
     * file is shown.
     *
     * @param text the text, or null for none
     */
    @MainThread
    public void setTranslatedText(@Nullable TranslatedText text) {
        mTranslatedText = text;
        layTextOver();
    }

    /** The picture showing, which text can be laid over, or null. */
    @Nullable
    private LargeImageView textPicture() {
        return (mType == PICTURE || mType == MOTION_PHOTO) && mContent instanceof LargeImageView
                ? (LargeImageView) mContent : null;
    }

    /** Lays the text views over the picture, or takes away the ones it has nothing for. */
    @MainThread
    private void layTextOver() {
        LargeImageView picture = textPicture();
        TranslatedText translated = picture == null ? null : mTranslatedText;
        RecognizedText recognized = picture == null ? null : mRecognizedText;
        if (translated == null && mTranslation != null) {
            removeView(mTranslation);
            mTranslation = null;
        } else if (translated != null && mTranslation == null) {
            mTranslation = new TranslatedTextView(getContext());
            mTranslation.setVisibility(INVISIBLE);
            addView(mTranslation, indexOfChild(picture) + 1, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (recognized == null && mTextSelection != null) {
            mTextSelection.setText(null);
            removeView(mTextSelection);
            mTextSelection = null;
            mTouchOnSelection = false;
        } else if (recognized != null) {
            if (mTextSelection == null) {
                mTextSelection = new TextSelectionView(getContext());
                mTextSelection.setVisibility(INVISIBLE);
                View below = mTranslation != null ? mTranslation : picture;
                addView(mTextSelection, indexOfChild(below) + 1, new LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
            }
            if (mTextSelection.getText() != recognized) {
                mTextSelection.setText(recognized);
            }
        }
        if (picture != null) {
            picture.setOnPictureMovedListener(
                    mTranslation != null || mTextSelection != null ? this::placeText : null);
            placeText();
        }
    }

    /** Puts the text where the picture is drawn now. */
    @MainThread
    private void placeText() {
        LargeImageView picture = textPicture();
        if (picture == null || !picture.getPictureToView(mPictureToView)) {
            // Shown once the picture has been, so it never flashes up where the picture is not.
            return;
        }
        TranslatedText translated = mTranslatedText;
        if (mTranslation != null && translated != null) {
            mTranslation.setText(translated.transform(mPictureToView));
            mTranslation.setVisibility(VISIBLE);
        }
        if (mTextSelection != null) {
            mTextSelection.setTextMatrix(mPictureToView);
            mTextSelection.setVisibility(VISIBLE);
        }
    }

    /** Takes the text views away, keeping the text for a picture shown again. */
    @MainThread
    private void removeTextViews() {
        if (mTranslation != null) {
            removeView(mTranslation);
            mTranslation = null;
        }
        if (mTextSelection != null) {
            mTextSelection.setText(null);
            removeView(mTextSelection);
            mTextSelection = null;
        }
        mTouchOnSelection = false;
    }

    /** Hears whether each file could be shown. */
    @MainThread
    public void setMediaListener(@Nullable MediaListener listener) {
        mListener = listener;
    }

    /**
     * What the file is shown as: what it was found to be, or what {@link #setMediaType} asked
     * for; {@link #UNKNOWN} while it is still being worked out.
     */
    @MainThread
    @MediaType
    public int getMediaType() {
        return mType;
    }

    /**
     * Shows the file as a kind of media regardless of what it was found to be, such as a picture
     * flat rather than as a sphere, or {@link #UNKNOWN} to go back to what it was found to be.
     * Showing a file as something it cannot be, such as a picture as a video, fails.
     */
    @MainThread
    public void setMediaType(@MediaType int type) {
        if (type == mOverride) {
            return;
        }
        mOverride = type;
        if (mDetection != null) {
            show(type == UNKNOWN ? mDetection.type : type);
        }
    }

    @MainThread
    private void load(@Nullable ImageLocation location) {
        if (location == null ? mLocation == null : location.equals(mLocation)) {
            return;
        }
        clearContent();
        mGeneration++;
        mLocation = location;
        // Read from the picture that was showing, so it means nothing over the next one.
        mRecognizedText = null;
        mTranslatedText = null;
        mDetection = null;
        mType = UNKNOWN;
        mReported = false;
        mFailed = false;
        // What it measured to was the last file's shape.
        requestLayout();
        if (location == null) {
            return;
        }
        final int generation = mGeneration;
        if (!location.isFile() && VideoView.isNetworkUri(location.uri())) {
            // A feed has nothing to read ahead of the player, and an RTSP camera nothing the
            // detector could open at all, so it is a video, played as VideoView plays feeds.
            onDetected(generation, new MediaDetector.Detection(VIDEO, false, null, null,
                    new float[] {0, 0, 1, 1}, null));
            return;
        }
        final Context context = getContext().getApplicationContext();
        mExecutor.execute(() -> {
            MediaDetector.Detection detection;
            try {
                detection = MediaDetector.detect(context, location);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Unable to work out what " + location + " is", e);
                detection = null;
            }
            final MediaDetector.Detection result = detection;
            mHandler.post(() -> onDetected(generation, result));
        });
    }

    @MainThread
    private void onDetected(int generation, @Nullable MediaDetector.Detection detection) {
        if (generation != mGeneration) {
            return;
        }
        if (detection == null) {
            reportFailed();
            return;
        }
        mDetection = detection;
        show(mOverride == UNKNOWN ? detection.type : mOverride);
    }

    /**
     * Measures to the shape of what shows, the right way up, as an ImageView that adjusts its
     * bounds measures to its picture's: a side left to wrap takes the length the other side
     * gives at that shape, and at two sides held to at most a length each it is the largest that
     * fits both. One whose shape is not known yet, which has none of its own, or which failed,
     * measures as a frame does.
     */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int[] media = shownSize();
        if (media == null) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        int[] measured = sizeFor(media[0], media[1], getPaddingLeft() + getPaddingRight(),
                getPaddingTop() + getPaddingBottom(), getSuggestedMinimumWidth(),
                getSuggestedMinimumHeight(), widthMeasureSpec, heightMeasureSpec);
        // Its children fill it, each placing what shows by the scale type.
        super.onMeasure(MeasureSpec.makeMeasureSpec(measured[0], MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measured[1], MeasureSpec.EXACTLY));
    }

    /**
     * The upright width and height of what shows, or null while it is still being worked out,
     * for a photo sphere or 360° video, which have no shape of their own to show at, for sound
     * with no cover, and once it fails: the error placeholder shows in place of the file, at no
     * shape of the file's.
     */
    @Nullable
    private int[] shownSize() {
        MediaDetector.Detection detection = mDetection;
        if (detection == null || mFailed || mType == PHOTOSPHERE || mType == SPHERICAL_VIDEO) {
            return null;
        }
        return detection.size;
    }

    /**
     * The width and height to measure to for media of a shape, as ImageView works them out for
     * a picture when it adjusts its bounds.
     *
     * @param padding the width and height of the padding, which is left out of the shape
     * @return the width and height, padding included
     */
    @VisibleForTesting
    @NonNull
    static int[] sizeFor(int mediaWidth, int mediaHeight, int horizontalPadding,
            int verticalPadding, int minimumWidth, int minimumHeight, int widthMeasureSpec,
            int heightMeasureSpec) {
        boolean resizeWidth = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.EXACTLY;
        boolean resizeHeight = MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY;
        float aspect = mediaWidth / (float) mediaHeight;
        int width = adjusted(Math.max(mediaWidth + horizontalPadding, minimumWidth),
                widthMeasureSpec);
        int height = adjusted(Math.max(mediaHeight + verticalPadding, minimumHeight),
                heightMeasureSpec);
        if (!resizeWidth && !resizeHeight) {
            return new int[] {width, height};
        }
        int contentWidth = Math.max(0, width - horizontalPadding);
        int contentHeight = Math.max(0, height - verticalPadding);
        if (contentHeight > 0 && Math.abs(contentWidth / (float) contentHeight - aspect) < 1e-7) {
            return new int[] {width, height};
        }
        if (resizeWidth) {
            int byHeight = Math.round(aspect * contentHeight) + horizontalPadding;
            if (!resizeHeight) {
                // The height is fixed, so the width follows it as far as the spec allows.
                width = adjusted(byHeight, widthMeasureSpec);
            }
            if (byHeight <= width) {
                return new int[] {byHeight, height};
            }
        }
        if (resizeHeight) {
            int byWidth = Math.round(contentWidth / aspect) + verticalPadding;
            if (!resizeWidth) {
                height = adjusted(byWidth, heightMeasureSpec);
            }
            if (byWidth <= height) {
                height = byWidth;
            }
        }
        return new int[] {width, height};
    }

    /** A length a side would like, as far as its measure spec allows it. */
    private static int adjusted(int desired, int measureSpec) {
        int size = MeasureSpec.getSize(measureSpec);
        switch (MeasureSpec.getMode(measureSpec)) {
            case MeasureSpec.EXACTLY:
                return size;
            case MeasureSpec.AT_MOST:
                return Math.min(desired, size);
            default:
                return desired;
        }
    }

    /** Shows the file as a kind of media, in place of whatever showed before. */
    @MainThread
    private void show(@MediaType int type) {
        ImageLocation location = mLocation;
        MediaDetector.Detection detection = mDetection;
        if (location == null || detection == null) {
            return;
        }
        clearContent();
        mType = type;
        mReported = false;
        mFailed = false;
        // Measured to this file's shape, or to none for a sphere.
        requestLayout();
        if ((type == VIDEO || type == SPHERICAL_VIDEO) && !detection.decodable) {
            // It would play its sound over nothing.
            reportFailed();
            return;
        }
        switch (type) {
            case PICTURE:
            case MOTION_PHOTO:
                showPicture(new LargeImageView(getContext()), location);
                layTextOver();
                break;
            case PANORAMA:
                showPicture(new PanoramaView(getContext()), location);
                break;
            case PHOTOSPHERE: {
                PhotosphereView sphere = new PhotosphereView(getContext());
                sphere.setGyroscopeEnabled(mGyroscopeEnabled);
                sphere.setImageLoadListener(imageListener());
                setContent(sphere);
                setLocation(sphere, location);
                break;
            }
            case VIDEO:
                showVideo(detection.playable != null ? detection.playable : location);
                break;
            case SPHERICAL_VIDEO:
                showSphericalVideo(detection.playable != null ? detection.playable : location,
                        detection);
                break;
            case AUDIO:
                showAudio(location, detection);
                break;
            case ANIMATION: {
                AnimationView animation = new AnimationView(getContext(), mAnimationExecutor);
                animation.setScaleType(mScaleType);
                animation.setImageLoadListener(imageListener());
                animation.setPlaybackListener(animationListener(animation));
                setContent(animation);
                animation.setLocation(location);
                break;
            }
            default:
                reportFailed();
                return;
        }
        holdHdr(detection.hdr && type != AUDIO);
    }

    @MainThread
    private void showPicture(@NonNull LargeImageView view, @NonNull ImageLocation location) {
        view.setScaleType(mScaleType);
        view.setImageLoadListener(imageListener());
        setContent(view);
        if (location.isFile()) {
            view.setFile(location.file());
        } else {
            view.setUri(location.uri());
        }
    }

    private static void setLocation(@NonNull PhotosphereView view,
            @NonNull ImageLocation location) {
        if (location.isFile()) {
            view.setFile(location.file());
        } else {
            view.setUri(location.uri());
        }
    }

    @NonNull
    private ImageLoadListener imageListener() {
        final int generation = mGeneration;
        final int type = mType;
        return new ImageLoadListener() {
            @Override
            public void onImageLoaded() {
                if (generation == mGeneration && type == mType) {
                    reportLoaded();
                }
            }

            @Override
            public void onImageFailed() {
                if (generation == mGeneration && type == mType) {
                    reportFailed();
                }
            }
        };
    }

    @NonNull
    private AnimationView.PlaybackListener animationListener(@NonNull AnimationView animation) {
        return new AnimationView.PlaybackListener() {
            @Override
            public void onPlay() {
                if (animation == mContent) {
                    reportPlayback(PLAYBACK_STARTED);
                }
            }

            @Override
            public void onPause() {
                if (animation == mContent) {
                    reportPlayback(PLAYBACK_PAUSED);
                }
            }

            @Override
            public void onEnd() {
                if (animation == mContent) {
                    reportPlayback(PLAYBACK_ENDED);
                }
            }
        };
    }

    @MainThread
    private void showVideo(@NonNull ImageLocation location) {
        VideoView video = new VideoView(getContext());
        video.setScaleType(mScaleType);
        video.setShouldLoop(mLooping);
        // Keys are this view's to hear, and it passes them on, so focus stays here.
        video.setFocusable(false);
        // Taps are this view's to decide, so the video does not play or pause on its own.
        video.setClickable(true);
        ViewCompat.setImportantForAccessibility(video,
                ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_NO);
        final int generation = mGeneration;
        video.setPrepareListener(new VideoView.PrepareListener() {
            @Override
            public void onPrepared() {
                if (generation == mGeneration) {
                    video.setVolume(mVolume);
                    mDuration = (int) Math.min(Integer.MAX_VALUE, video.getDurationMillis());
                    reportLoaded();
                    invalidate();
                }
            }

            @Override
            public void onPrepareFailed() {
                if (generation == mGeneration) {
                    reportFailed();
                }
            }
        });
        video.setEventListener(new VideoView.EventListener() {
            @Override
            public void onPlay() {
                startProgress();
                if (generation == mGeneration) {
                    cancelVideoPause();
                    reportPlayback(PLAYBACK_STARTED);
                }
            }

            @Override
            public void onPause() {
                updateProgress();
                if (generation != mGeneration) {
                    return;
                }
                cancelVideoPause();
                Runnable pause = new Runnable() {
                    @Override
                    public void run() {
                        if (mVideoPause == this) {
                            mVideoPause = null;
                            reportPlayback(PLAYBACK_PAUSED);
                        }
                    }
                };
                mVideoPause = pause;
                mHandler.post(pause);
            }
        });
        video.setOnCompletionListener(player -> {
            if (generation == mGeneration) {
                cancelVideoPause();
                reportPlayback(PLAYBACK_ENDED);
            }
        });
        setContent(video);
        if (location.isFile()) {
            video.setFile(location.file());
        } else {
            video.setUri(location.uri());
        }
    }

    @MainThread
    private void showSphericalVideo(@NonNull ImageLocation location,
            @NonNull MediaDetector.Detection detection) {
        PhotosphereView sphere = new PhotosphereView(getContext());
        sphere.setGyroscopeEnabled(mGyroscopeEnabled);
        setContent(sphere);
        float[] eye = detection.eye;
        final int generation = mGeneration;
        sphere.showVideo(detection.sphere, eye[0], eye[1], eye[2], eye[3], detection.transfer,
                surface -> {
                    if (generation != mGeneration) {
                        surface.release();
                        return;
                    }
                    MediaPlayer player = mPlayer;
                    if (player != null && mPlayerPrepared) {
                        // A new surface for a prepared player, as after the view came back: it
                        // carries on from where it was.
                        player.setSurface(surface);
                        surface.release();
                        return;
                    }
                    // A player still being prepared may hold a surface that has already gone,
                    // as when the sphere moves onto the HDR surface just after it starts, so it
                    // is prepared again with this one.
                    preparePlayer(location, -1, -1, surface, true);
                });
    }

    @MainThread
    private void showAudio(@NonNull ImageLocation location,
            @NonNull MediaDetector.Detection detection) {
        ImageView image = new ImageView(getContext());
        Bitmap cover = null;
        if (detection.coverArt != null) {
            cover = BitmapFactory.decodeByteArray(detection.coverArt, 0,
                    detection.coverArt.length);
        }
        if (cover != null) {
            image.setScaleType(mScaleType);
            image.setImageBitmap(cover);
        } else {
            image.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            image.setImageDrawable(mAudioPlaceholder);
        }
        setContent(image);
        preparePlayer(location, -1, -1, null, true);
    }

    /** Replaces what shows with a view filling this one. */
    @MainThread
    private void setContent(@NonNull View view) {
        mContent = view;
        addView(view, 0, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** Takes away what shows, and stops anything playing. */
    @MainThread
    private void clearContent() {
        cancelVideoPause();
        reportPlayback(PLAYBACK_PAUSED);
        stopClip();
        releasePlayer();
        removeTextViews();
        if (mContent != null) {
            if (mContent instanceof PhotosphereView) {
                ((PhotosphereView) mContent).clearVideo();
            } else if (mContent instanceof AnimationView) {
                ((AnimationView) mContent).release();
            } else if (mContent instanceof LargeImageView) {
                // Detached, it would keep its low-resolution copy for a return that won't come.
                ((LargeImageView) mContent).setFile(null);
            }
            removeView(mContent);
            mContent = null;
        }
        mPosition = 0;
        mDuration = 0;
        holdHdr(false);
        // A video pauses as it is taken away, which was told above. What replaces it starts
        // afresh.
        cancelVideoPause();
        mPlayback = PLAYBACK_NONE;
        mStartHeld = false;
        invalidate();
    }

    // ---------- Reporting ----------

    @MainThread
    private void reportLoaded() {
        if (mReported) {
            return;
        }
        mReported = true;
        if (mListener != null) {
            mListener.onMediaLoaded(mType);
        }
        if (mStartHeld) {
            // An animation starts as soon as it is decoded, a moment before it is reported.
            mStartHeld = false;
            reportPlayback(PLAYBACK_STARTED);
        }
    }

    /**
     * Tells the listener what playback did, once for each change: a start whenever it was not
     * playing, and a pause or an end only after a start. Nothing is told before the file is
     * reported loaded; a start then waits for it.
     */
    @MainThread
    private void reportPlayback(@Playback int playback) {
        if (!mReported) {
            mStartHeld = playback == PLAYBACK_STARTED;
            return;
        }
        if (playback == PLAYBACK_STARTED ? mPlayback == PLAYBACK_STARTED
                : mPlayback != PLAYBACK_STARTED) {
            return;
        }
        mPlayback = playback;
        if (mListener == null) {
            return;
        }
        switch (playback) {
            case PLAYBACK_STARTED:
                mListener.onPlaybackStarted();
                break;
            case PLAYBACK_PAUSED:
                mListener.onPlaybackPaused();
                break;
            case PLAYBACK_ENDED:
                mListener.onPlaybackEnded();
                break;
            default:
                break;
        }
    }

    /** Drops a video's pause that has not been reported yet. */
    @MainThread
    private void cancelVideoPause() {
        if (mVideoPause != null) {
            mHandler.removeCallbacks(mVideoPause);
            mVideoPause = null;
        }
    }

    /**
     * Shows the error placeholder in place of the file and reports it once, whether or not it
     * showed first: a video can show, then fail to play.
     */
    @MainThread
    private void reportFailed() {
        if (mFailed) {
            return;
        }
        mReported = true;
        mFailed = true;
        clearContent();
        // It no longer measures at the file's shape.
        requestLayout();
        invalidate();
        if (mListener != null) {
            mListener.onMediaFailed();
        }
    }

    // ---------- Playing ----------

    /**
     * Prepares the player.
     *
     * @param offset where in the file what plays starts, or -1 for all of it
     * @param length how long it is, or -1
     * @param surface where its frames go, or null for sound alone
     * @param report whether being ready, or failing, is the file's own outcome
     */
    @MainThread
    private void preparePlayer(@NonNull ImageLocation location, long offset, long length,
            @Nullable Surface surface, final boolean report) {
        releasePlayer();
        final int generation = mGeneration;
        final MediaPlayer player = new MediaPlayer();
        mPlayer = player;
        mPlayerPrepared = false;
        final Context context = getContext().getApplicationContext();
        // A provider's file can be a call to another process away, so it opens off this thread.
        mExecutor.execute(() -> {
            ParcelFileDescriptor descriptor = null;
            IOException failure = null;
            try {
                descriptor = location.openDescriptor(context);
            } catch (IOException e) {
                failure = e;
            }
            final ParcelFileDescriptor opened = descriptor;
            final IOException error = failure;
            mHandler.post(() -> {
                if (generation != mGeneration || player != mPlayer) {
                    closeQuietly(opened);
                    if (surface != null) {
                        surface.release();
                    }
                    return;
                }
                startPlayer(player, generation, location, opened, error, offset, length,
                        surface, report);
            });
        });
    }

    /**
     * Hands the player its file, once open, and prepares it.
     *
     * @param descriptor the open file, or null when it could not be opened
     * @param error why it could not be opened, or null
     */
    @MainThread
    private void startPlayer(@NonNull MediaPlayer player, int generation,
            @NonNull ImageLocation location, @Nullable ParcelFileDescriptor descriptor,
            @Nullable IOException error, long offset, long length, @Nullable Surface surface,
            final boolean report) {
        try {
            if (descriptor == null) {
                throw error != null ? error : new IOException("Nothing to read");
            }
            if (offset >= 0) {
                player.setDataSource(descriptor.getFileDescriptor(), offset, length);
            } else {
                player.setDataSource(descriptor.getFileDescriptor());
            }
            if (surface != null) {
                player.setSurface(surface);
            }
            if (Build.VERSION.SDK_INT >= 21) {
                player.setAudioAttributes(new AudioAttributes.Builder()
                        .setContentType(surface == null ? AudioAttributes.CONTENT_TYPE_MUSIC
                                : AudioAttributes.CONTENT_TYPE_MOVIE)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build());
            } else {
                player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            final ParcelFileDescriptor held = descriptor;
            player.setOnPreparedListener(prepared -> {
                closeQuietly(held);
                if (generation != mGeneration || prepared != mPlayer) {
                    return;
                }
                mPlayerPrepared = true;
                prepared.setVolume(mVolume, mVolume);
                mDuration = safeDuration(prepared);
                if (report) {
                    reportLoaded();
                }
                if (mHolding) {
                    prepared.start();
                    startProgress();
                    reportPlayback(PLAYBACK_STARTED);
                }
                invalidate();
            });
            player.setOnErrorListener((failed, what, extra) -> {
                closeQuietly(held);
                Log.w(TAG, "Unable to play " + location + " (" + what + ", " + extra + ")");
                if (generation == mGeneration && failed == mPlayer) {
                    // Once prepared, only the decoder or the media server giving up fails it.
                    boolean fatal = !mPlayerPrepared || VideoView.isFatal(what);
                    releasePlayer();
                    if (!fatal) {
                        return true;
                    }
                    if (report) {
                        reportFailed();
                    } else {
                        // A motion photo's clip: its still shows again.
                        stopClip();
                    }
                }
                return true;
            });
            player.setOnCompletionListener(completed -> {
                if (generation == mGeneration && completed == mPlayer) {
                    mPosition = mDuration;
                    invalidate();
                    reportPlayback(PLAYBACK_ENDED);
                    if (mType == MOTION_PHOTO) {
                        stopClip();
                    }
                }
            });
            player.prepareAsync();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to play " + location, e);
            closeQuietly(descriptor);
            releasePlayer();
            if (report) {
                reportFailed();
            }
        } finally {
            if (surface != null) {
                surface.release();
            }
        }
    }

    private static void closeQuietly(@Nullable ParcelFileDescriptor descriptor) {
        if (descriptor == null) {
            return;
        }
        try {
            descriptor.close();
        } catch (IOException e) {
            Log.w(TAG, "Unable to close a file", e);
        }
    }

    private static int safeDuration(@NonNull MediaPlayer player) {
        try {
            return Math.max(0, player.getDuration());
        } catch (IllegalStateException notPrepared) {
            return 0;
        }
    }

    @MainThread
    private void releasePlayer() {
        MediaPlayer player = mPlayer;
        mPlayer = null;
        mPlayerPrepared = false;
        if (player != null) {
            player.release();
            // Whatever it was playing stops with it.
            reportPlayback(PLAYBACK_PAUSED);
        }
        releasePlaybackSession();
    }

    /**
     * Answers the playback keys while the view has focus, as {@link VideoView} does: Space or K
     * plays and pauses, J and L skip ten seconds back and forward, the left and right arrows five,
     * M mutes, and the media keys do what they say. Headsets and remotes reach a playing video or
     * recording through a media session, focused or not.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (mContent instanceof VideoView) {
            return mContent.onKeyDown(keyCode, event);
        }
        if (mPlayer != null && PlaybackKeys.onKeyDown(keyCode, event, mPlayerKeys)) {
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (mContent instanceof VideoView) {
            return mContent.onKeyUp(keyCode, event);
        }
        if (mPlayer != null && PlaybackKeys.onKeyUp(keyCode)) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    /**
     * Whether a recording playing here takes the media keys. A camera showing its own recording
     * for confirmation keeps them for its shutter instead.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void setPlaybackSessionEnabled(boolean enabled) {
        mPlaybackSessionEnabled = enabled;
        if (!enabled) {
            releasePlaybackSession();
        }
    }

    /** Tells the media session whether a recording plays, making one at the first play. */
    @MainThread
    private void updatePlaybackSession(boolean playing) {
        if (Build.VERSION.SDK_INT < 21 || !mPlaybackSessionEnabled) {
            return;
        }
        if (mPlaybackSession == null) {
            if (!playing) {
                return;
            }
            mPlaybackSession = PlaybackSession.create(getContext(), mPlayerKeys);
        }
        if (mPlaybackSession != null) {
            ((PlaybackSession) mPlaybackSession).setPlaying(playing);
        }
    }

    /** Gives the media keys back. */
    @MainThread
    private void releasePlaybackSession() {
        if (Build.VERSION.SDK_INT >= 21 && mPlaybackSession != null) {
            ((PlaybackSession) mPlaybackSession).release();
        }
        mPlaybackSession = null;
    }

    /** The media session of a playing recording, or null before its first play. */
    @VisibleForTesting
    @Nullable
    @RequiresApi(21)
    PlaybackSession getPlaybackSession() {
        return (PlaybackSession) mPlaybackSession;
    }

    /** Whether M has silenced a recording, for a test to read. */
    @VisibleForTesting
    boolean isMuted() {
        return mMuted;
    }

    /** Whether a video or recording is playing. */
    @MainThread
    public boolean isPlaying() {
        if (mContent instanceof VideoView) {
            return ((VideoView) mContent).isPlaying();
        }
        if (mContent instanceof AnimationView) {
            return ((AnimationView) mContent).isPlaying();
        }
        try {
            return mPlayer != null && mPlayerPrepared && mPlayer.isPlaying();
        } catch (IllegalStateException released) {
            return false;
        }
    }

    /**
     * Plays a video, 360° video or recording from where it was paused.
     *
     * @return false if what shows does not play, or is not ready yet
     */
    @MainThread
    public boolean play() {
        if (mContent instanceof VideoView) {
            return ((VideoView) mContent).play();
        }
        if (mContent instanceof AnimationView) {
            return ((AnimationView) mContent).play();
        }
        if (mType == MOTION_PHOTO || mPlayer == null || !mPlayerPrepared) {
            return false;
        }
        if (mPosition >= mDuration && mDuration > 0) {
            mPlayer.seekTo(0);
        }
        mPlayer.start();
        startProgress();
        updatePlaybackSession(true);
        reportPlayback(PLAYBACK_STARTED);
        return true;
    }

    /**
     * Pauses a video, 360° video or recording.
     *
     * @return false if nothing is playing
     */
    @MainThread
    public boolean pause() {
        if (mContent instanceof VideoView) {
            return ((VideoView) mContent).pause();
        }
        if (mContent instanceof AnimationView) {
            return ((AnimationView) mContent).pause();
        }
        if (!isPlaying()) {
            return false;
        }
        mPlayer.pause();
        updateProgress();
        updatePlaybackSession(false);
        reportPlayback(PLAYBACK_PAUSED);
        return true;
    }

    /** Plays a motion photo's clip over its still, for as long as it is held. */
    @MainThread
    private void startClip() {
        MediaDetector.Detection detection = mDetection;
        ImageLocation location = mLocation;
        if (detection == null || detection.motionPhoto == null || location == null
                || mHolding || !detection.decodable) {
            // A clip no decoder here takes would hold a blank over the still.
            return;
        }
        mHolding = true;
        final TextureView clip = new TextureView(getContext());
        mClipView = clip;
        final long offset = detection.motionPhoto.getVideoOffset();
        final long length = detection.motionPhoto.getVideoLength();
        final int generation = mGeneration;
        clip.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(@NonNull SurfaceTexture texture, int width,
                    int height) {
                if (generation != mGeneration || clip != mClipView) {
                    return;
                }
                fitClip(clip, location, offset, length);
                preparePlayer(location, offset, length, new Surface(texture), false);
            }

            @Override
            public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture texture, int width,
                    int height) {}

            @Override
            public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture texture) {
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(@NonNull SurfaceTexture texture) {}
        });
        // Laid out after the still, so it is placed over where the still now is.
        clip.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop,
                oldRight, oldBottom) -> {
            if (clip == mClipView) {
                placeClip();
            }
        });
        addView(clip, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** Reads the clip's size, then places it over the still as the still is placed. */
    @MainThread
    private void fitClip(@NonNull final TextureView clip, @NonNull final ImageLocation location,
            final long offset, final long length) {
        final Context context = getContext().getApplicationContext();
        mExecutor.execute(() -> {
            final int[] size = clipSize(context, location, offset, length);
            mHandler.post(() -> {
                if (size == null || clip != mClipView) {
                    return;
                }
                mClipSize = size;
                placeClip();
            });
        });
    }

    /** Places the clip showing over its still, once its size is known. */
    @MainThread
    private void placeClip() {
        TextureView clip = mClipView;
        int[] size = mClipSize;
        if (clip == null || size == null) {
            return;
        }
        LargeImageView still = mContent instanceof LargeImageView
                ? (LargeImageView) mContent : null;
        clip.setTransform(clipTransform(size[0], size[1], clip.getWidth(), clip.getHeight(),
                mScaleType, still == null ? null : still.getUprightSize(),
                still == null ? null : still.getShownBounds()));
    }

    /**
     * The TextureView transform that places a motion photo's clip. It plays over its still
     * wherever the still shows, as the scale type placed it or as far as it was zoomed: fitted
     * inside the still's pixels, then moved and stretched with them. A clip the still's shape,
     * as a camera records one, covers it exactly, whatever their resolutions. Placing the clip by
     * its own size instead would shrink it under the still for CENTER, CENTER_INSIDE and MATRIX,
     * which place a picture by its pixels.
     *
     * @param stillSize the still's upright width and height, or null while it has not opened,
     *     when the clip is placed by the scale type alone
     * @param still where the still shows in the view, or null while it has not opened
     */
    @VisibleForTesting
    @NonNull
    static Matrix clipTransform(int clipWidth, int clipHeight, int viewWidth, int viewHeight,
            @NonNull ImageView.ScaleType scaleType, @Nullable int[] stillSize,
            @Nullable RectF still) {
        Matrix placed;
        if (stillSize == null || still == null || still.isEmpty()) {
            placed = TransformMath.scaleType(scaleType, clipWidth, clipHeight, viewWidth,
                    viewHeight);
        } else {
            RectF stillPixels = new RectF(0, 0, stillSize[0], stillSize[1]);
            placed = new Matrix();
            placed.setRectToRect(new RectF(0, 0, clipWidth, clipHeight), stillPixels,
                    Matrix.ScaleToFit.CENTER);
            Matrix shown = new Matrix();
            shown.setRectToRect(stillPixels, still, Matrix.ScaleToFit.FILL);
            placed.postConcat(shown);
        }
        return TransformMath.asTextureTransform(placed, clipWidth, clipHeight, viewWidth,
                viewHeight);
    }

    /** A clip's upright width and height, or null if they cannot be read. */
    @WorkerThread
    @Nullable
    private static int[] clipSize(@NonNull Context context, @NonNull ImageLocation location,
            long offset, long length) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try (ParcelFileDescriptor descriptor = location.openDescriptor(context)) {
            retriever.setDataSource(descriptor.getFileDescriptor(), offset, length);
            int width = parse(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int height = parse(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rotation = Build.VERSION.SDK_INT >= 17 ? parse(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)) : 0;
            // The decoder turns the frames itself, so what arrives is already upright.
            boolean turned = rotation == 90 || rotation == 270;
            return width > 0 && height > 0 ? new int[] {turned ? height : width,
                    turned ? width : height} : null;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to read the clip of " + location, e);
            return null;
        } finally {
            try {
                retriever.release();
            } catch (IOException | RuntimeException ignored) {
                // Nothing more to let go of.
            }
        }
    }

    private static int parse(@Nullable String number) {
        try {
            return number == null ? 0 : Integer.parseInt(number.trim());
        } catch (NumberFormatException malformed) {
            return 0;
        }
    }

    /** Stops a motion photo's clip and shows its still again. */
    @MainThread
    private void stopClip() {
        if (!mHolding && mClipView == null) {
            return;
        }
        mHolding = false;
        if (mType == MOTION_PHOTO) {
            releasePlayer();
        }
        if (mClipView != null) {
            removeView(mClipView);
            mClipView = null;
        }
        mClipSize = null;
        mPosition = 0;
        mDuration = 0;
        invalidate();
    }

    // ---------- Gestures ----------

    @Override
    public boolean dispatchTouchEvent(@NonNull MotionEvent event) {
        mGestures.onTouchEvent(event);
        int action = event.getActionMasked();
        if (mHolding) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                stopClip();
            }
            // The still stays where it was while its clip plays.
            return true;
        }
        TextSelectionView selection = mTextSelection;
        View content = mContent;
        if (selection != null && selection.getVisibility() == VISIBLE && content != null) {
            if (action == MotionEvent.ACTION_DOWN) {
                mSwallowingTouch = false;
                mTouchOnSelection = selection.claimsTouchAt(event.getX() - selection.getLeft(),
                        event.getY() - selection.getTop());
            }
            // A touch on the selection is the selection's. Every other one zooms and pans the
            // picture, even over a word, and a long press on a word selects it.
            boolean handled = mSwallowingTouch
                    || dispatchToChild(mTouchOnSelection ? selection : content, event);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mTouchOnSelection = false;
                mSwallowingTouch = false;
            }
            return handled || action == MotionEvent.ACTION_DOWN;
        }
        boolean handled = super.dispatchTouchEvent(event);
        return handled || action == MotionEvent.ACTION_DOWN;
    }

    /** Hands a touch to one child, in its own coordinates. */
    private boolean dispatchToChild(@NonNull View child, @NonNull MotionEvent event) {
        MotionEvent local = MotionEvent.obtain(event);
        local.offsetLocation(getScrollX() - child.getLeft(), getScrollY() - child.getTop());
        boolean handled = child.dispatchTouchEvent(local);
        local.recycle();
        return handled;
    }

    /**
     * Selects the word under a long press, if there is one, and hands the rest of the touch to
     * the selection rather than the picture.
     *
     * @return whether a word was selected
     */
    private boolean selectWordUnder(@NonNull MotionEvent event) {
        TextSelectionView selection = mTextSelection;
        View content = mContent;
        if (selection == null || selection.getVisibility() != VISIBLE || content == null
                || mTouchOnSelection || mSwallowingTouch) {
            return false;
        }
        if (!selection.selectWordIfAt(event.getX() - selection.getLeft(),
                event.getY() - selection.getTop())) {
            return false;
        }
        // What the picture was doing with the finger stops there.
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        dispatchToChild(content, cancel);
        cancel.recycle();
        // The rest of the touch goes nowhere: the selection never saw it begin.
        mSwallowingTouch = true;
        return true;
    }

    /**
     * Takes no part in taps and holds itself: the gesture detector, which sees every touch,
     * answers them. A view the app listens to for clicks or holds would otherwise answer a tap
     * here too, playing and pausing at once.
     */
    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        return isEnabled();
    }

    /** A tap: plays or pauses, where tapping does. */
    @Override
    public boolean performClick() {
        boolean handled = super.performClick();
        if (!mTapToPlay || (mType != VIDEO && mType != SPHERICAL_VIDEO && mType != AUDIO
                && mType != ANIMATION)) {
            return handled;
        }
        if (isPlaying()) {
            pause();
        } else {
            play();
        }
        return true;
    }

    /** A hold, which accessibility services also send: plays a motion photo's clip once. */
    @Override
    public boolean performLongClick() {
        boolean handled = super.performLongClick();
        if (mType == MOTION_PHOTO && mHoldToPlay) {
            startClip();
            return true;
        }
        return handled;
    }

    /** Taps and holds anywhere on the view. */
    private final class Gestures extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(@NonNull MotionEvent event) {
            return true;
        }

        @Override
        public boolean onSingleTapConfirmed(@NonNull MotionEvent event) {
            return performClick();
        }

        @Override
        public void onLongPress(@NonNull MotionEvent event) {
            if (selectWordUnder(event)) {
                return;
            }
            if (mType != MOTION_PHOTO || !mHoldToPlay) {
                // Whatever shows, a hold reaches the app's long-click listener, such as a chat's
                // long press to share. The picture or video under the finger keeps the touch.
                performLongClick();
                return;
            }
            // What the still was doing with the finger stops there.
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            if (mTextSelection != null && mContent != null) {
                // Touches go straight to the picture while there is text over it.
                dispatchToChild(mContent, cancel);
            } else {
                MediaView.super.dispatchTouchEvent(cancel);
            }
            cancel.recycle();
            startClip();
        }
    }

    // ---------- Progress ----------

    @MainThread
    private void startProgress() {
        removeCallbacks(mProgressStep);
        ViewCompat.postOnAnimation(this, mProgressStep);
    }

    @MainThread
    private void updateProgress() {
        int position = mPosition;
        int duration = mDuration;
        try {
            if (mContent instanceof VideoView) {
                VideoView video = (VideoView) mContent;
                // A video played while it prepares again, as one put back on screen does, has a
                // player that cannot be asked yet.
                if (!video.isPrepared()) {
                    return;
                }
                if (video.isPlaying() || duration > 0) {
                    // Whichever player plays it: the platform's, or media3's for a feed.
                    position = (int) Math.min(Integer.MAX_VALUE, video.getPositionMillis());
                    duration = (int) Math.min(Integer.MAX_VALUE, video.getDurationMillis());
                }
            } else if (mPlayer != null && mPlayerPrepared) {
                position = mPlayer.getCurrentPosition();
                duration = mPlayer.getDuration();
            }
        } catch (IllegalStateException notReady) {
            return;
        }
        if (position != mPosition || duration != mDuration) {
            mPosition = position;
            mDuration = duration;
            invalidate();
        }
    }

    @Override
    protected void dispatchDraw(@NonNull Canvas canvas) {
        super.dispatchDraw(canvas);
        if (mFailed && mErrorPlaceholder != null) {
            drawCentered(canvas, mErrorPlaceholder);
        }
        if (!mProgressVisible || mDuration <= 0 || mProgressHeight <= 0) {
            return;
        }
        float fraction = Math.max(0, Math.min(1, mPosition / (float) mDuration));
        if (fraction <= 0) {
            return;
        }
        canvas.drawRect(0, getHeight() - mProgressHeight, getWidth() * fraction, getHeight(),
                mProgressPaint);
    }

    /**
     * Draws a drawable in the middle of the view: at its own size, shrunk to fit if it is
     * larger, or over the whole view if it has no size of its own, as the library's icons do.
     */
    @MainThread
    private void drawCentered(@NonNull Canvas canvas, @NonNull Drawable drawable) {
        int width = drawable.getIntrinsicWidth();
        int height = drawable.getIntrinsicHeight();
        if (width <= 0 || height <= 0) {
            drawable.setBounds(0, 0, getWidth(), getHeight());
        } else {
            float scale = Math.min(1, Math.min((float) getWidth() / width,
                    (float) getHeight() / height));
            int shownWidth = Math.round(width * scale);
            int shownHeight = Math.round(height * scale);
            int left = (getWidth() - shownWidth) / 2;
            int top = (getHeight() - shownHeight) / 2;
            drawable.setBounds(left, top, left + shownWidth, top + shownHeight);
        }
        drawable.draw(canvas);
    }

    /** How far what plays has got, as a fraction, for tests. */
    @VisibleForTesting
    float getProgress() {
        return mDuration <= 0 ? 0 : Math.max(0, Math.min(1, mPosition / (float) mDuration));
    }

    // ---------- HDR ----------

    /** Holds the window in HDR colour mode, or lets go of it. */
    @MainThread
    private void holdHdr(boolean hdr) {
        boolean want = hdr && mAttached;
        if (want && mHdrWindow == null) {
            Window window = HdrColorMode.windowOf(this);
            if (window != null) {
                HdrColorMode.acquire(window);
                mHdrWindow = window;
            }
        } else if (!want && mHdrWindow != null) {
            HdrColorMode.release(mHdrWindow);
            mHdrWindow = null;
        }
    }

    /** Whether the view holds its window in HDR colour mode, for tests. */
    @VisibleForTesting
    boolean isHoldingHdr() {
        return mHdrWindow != null;
    }

    // ---------- Settings ----------

    /** Whether a tap plays and pauses a video, 360° video or recording. On by default. */
    @MainThread
    public void setTapToPlayEnabled(boolean enabled) {
        mTapToPlay = enabled;
    }

    @MainThread
    public boolean isTapToPlayEnabled() {
        return mTapToPlay;
    }

    /** Whether holding a motion photo plays its clip. On by default. */
    @MainThread
    public void setHoldToPlayEnabled(boolean enabled) {
        mHoldToPlay = enabled;
        if (!enabled) {
            stopClip();
        }
    }

    @MainThread
    public boolean isHoldToPlayEnabled() {
        return mHoldToPlay;
    }

    /** Whether the progress line shows along the bottom edge. On by default. */
    @MainThread
    public void setProgressVisible(boolean visible) {
        mProgressVisible = visible;
        invalidate();
    }

    @MainThread
    public boolean isProgressVisible() {
        return mProgressVisible;
    }

    /** Sets the progress line's colour, in place of the theme's colorControlActivated. */
    @MainThread
    public void setProgressColor(@ColorInt int color) {
        mProgressPaint.setColor(color);
        invalidate();
    }

    /** Sets the progress line's thickness. */
    @MainThread
    public void setProgressHeight(@Px int height) {
        mProgressHeight = height;
        invalidate();
    }

    /**
     * Sets what shows for sound with no cover picture, in place of the library's icon, or
     * nothing for null.
     */
    @MainThread
    public void setAudioPlaceholder(@Nullable Drawable placeholder) {
        mAudioPlaceholder = placeholder;
        if (mType == AUDIO && mContent instanceof ImageView && (mDetection == null
                || mDetection.coverArt == null)) {
            ((ImageView) mContent).setImageDrawable(placeholder);
        }
    }

    /**
     * Sets what shows in place of a file that cannot be shown, instead of the library's icon,
     * or nothing for null. It is drawn in the middle of the view, at its own size or smaller to
     * fit; one with no size of its own is given the whole view.
     */
    @MainThread
    public void setErrorPlaceholder(@Nullable Drawable placeholder) {
        mErrorPlaceholder = placeholder;
        invalidate();
    }

    /** What shows in place of a file that cannot be shown, or null for nothing. */
    @MainThread
    @Nullable
    public Drawable getErrorPlaceholder() {
        return mErrorPlaceholder;
    }

    /**
     * Does nothing: HDR pictures and videos show in HDR wherever the file is HDR and the display
     * can show it.
     *
     * @deprecated Whether something shows in HDR is the media's and the display's to decide.
     */
    @Deprecated
    @MainThread
    public void setHdrEnabled(boolean enabled) {}

    /**
     * Always true: HDR content shows in HDR wherever the display can.
     *
     * @deprecated Whether something shows in HDR is the media's and the display's to decide.
     */
    @Deprecated
    @MainThread
    public boolean isHdrEnabled() {
        return true;
    }

    /**
     * Whether turning the phone looks around a photo sphere or 360° video. Off by default;
     * nothing happens on a phone without a rotation sensor.
     */
    @MainThread
    public void setGyroscopeEnabled(boolean enabled) {
        mGyroscopeEnabled = enabled;
        if (mContent instanceof PhotosphereView) {
            ((PhotosphereView) mContent).setGyroscopeEnabled(enabled);
        }
    }

    @MainThread
    public boolean isGyroscopeEnabled() {
        return mGyroscopeEnabled;
    }

    /**
     * Places pictures and videos where {@link ImageView} places a picture of the same size for
     * each scale type. {@link ImageView.ScaleType#FIT_CENTER}, the default, shows all of each in
     * the middle; {@link ImageView.ScaleType#CENTER_CROP} fills the view, cropping evenly what
     * overflows, as a camera preview or a thumbnail does; {@link ImageView.ScaleType#MATRIX}
     * leaves each unscaled in the top left corner, as an ImageView with no matrix set does.
     * Pictures, motion photos and their clips, videos, animated pictures and the covers of
     * recordings are all placed alike.
     *
     * <p>A picture can be pinched out from where it opens until all of it shows, unless it
     * opens smaller than that. A panorama still opens filling the view from top to bottom to pan
     * along, and a photo sphere or 360&deg; video still fills the view to look around. What
     * shows already is placed again. The {@code android:scaleType} attribute sets it too.</p>
     */
    @MainThread
    public void setScaleType(@NonNull ImageView.ScaleType scaleType) {
        mScaleType = scaleType;
        if (mContent instanceof LargeImageView) {
            ((LargeImageView) mContent).setScaleType(scaleType);
        } else if (mContent instanceof VideoView) {
            ((VideoView) mContent).setScaleType(scaleType);
        } else if (mContent instanceof AnimationView) {
            ((AnimationView) mContent).setScaleType(scaleType);
        } else if (mContent instanceof ImageView && mDetection != null
                && mDetection.coverArt != null) {
            ((ImageView) mContent).setScaleType(scaleType);
        }
        placeClip();
    }

    /** How pictures and videos are placed. See {@link #setScaleType}. */
    @MainThread
    @NonNull
    public ImageView.ScaleType getScaleType() {
        return mScaleType;
    }

    /**
     * Plays videos round from the beginning each time they end. Off by default; the
     * {@code mediaLooping} attribute sets it too.
     */
    @MainThread
    public void setLooping(boolean looping) {
        mLooping = looping;
        if (mContent instanceof VideoView) {
            ((VideoView) mContent).setShouldLoop(looping);
        }
    }

    @MainThread
    public boolean isLooping() {
        return mLooping;
    }

    /**
     * How loud videos and sound play, from 0 for silent to 1, the default, for as loud as the
     * media volume allows. The {@code mediaVolume} attribute sets it too.
     */
    @MainThread
    public void setVolume(float volume) {
        mVolume = Math.max(0f, Math.min(1f, volume));
        if (mContent instanceof VideoView && mReported && !mFailed) {
            // Reported means prepared, and only a prepared player takes a volume.
            ((VideoView) mContent).setVolume(mVolume);
        } else if (mPlayer != null && mPlayerPrepared) {
            mPlayer.setVolume(mVolume, mVolume);
        }
    }

    @MainThread
    public float getVolume() {
        return mVolume;
    }

    @VisibleForTesting
    void setExecutor(@NonNull Executor executor) {
        mExecutor = executor;
        mAnimationExecutor = executor;
    }

    /** What shows the file, for tests. */
    @VisibleForTesting
    @Nullable
    View getContentView() {
        return mContent;
    }

    // ---------- Lifecycle ----------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAttached = true;
        if (mDetection != null) {
            holdHdr(mDetection.hdr && mType != AUDIO);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        mAttached = false;
        stopClip();
        if (mType == AUDIO || mType == SPHERICAL_VIDEO) {
            // Playback stops with the view; it prepares again when shown again.
            pause();
        }
        releasePlaybackSession();
        holdHdr(false);
        removeCallbacks(mProgressStep);
        super.onDetachedFromWindow();
    }

    /** Whether the file could not be shown, so the error placeholder shows, for tests. */
    @VisibleForTesting
    boolean hasFailed() {
        return mFailed;
    }

    /** A note, the library's icon for sound with no cover picture. */
    private static final class NoteDrawable extends Drawable {
        /** Draws the note. */
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        /** The note's outline, in a 24-unit box. */
        private final Path mPath = new Path();

        /** The note, scaled to the bounds. */
        private final Path mScaled = new Path();

        NoteDrawable(@ColorInt int color) {
            mPaint.setColor(color);
            // A head and a stem with a flag, in a 24 unit box.
            mPath.addCircle(9, 17, 4, Path.Direction.CW);
            mPath.addRect(11, 4, 13, 17, Path.Direction.CW);
            mPath.moveTo(13, 4);
            mPath.lineTo(19, 6);
            mPath.lineTo(19, 9);
            mPath.lineTo(13, 7);
            mPath.close();
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            float size = Math.min(bounds.width(), bounds.height()) * PLACEHOLDER_FRACTION;
            Matrix matrix = new Matrix();
            matrix.setScale(size / 24, size / 24);
            matrix.postTranslate(bounds.exactCenterX() - size / 2,
                    bounds.exactCenterY() - size / 2);
            mPath.transform(matrix, mScaled);
            canvas.drawPath(mScaled, mPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            mPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter filter) {
            mPaint.setColorFilter(filter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * A picture struck out, the library's icon for a file that cannot be shown: a frame with a
     * hill inside, and a line across it from corner to corner.
     */
    private static final class ErrorDrawable extends Drawable {
        /** The hill's outline, as line segments in a 24-unit box. */
        private static final float[] HILL = {6, 16, 10, 11, 10, 11, 13, 14.5f, 13, 14.5f, 15,
                12.5f, 15, 12.5f, 18, 16};

        /** Fills the frame. */
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        /** Draws the hill and the line across. */
        private final Paint mLines = new Paint(Paint.ANTI_ALIAS_FLAG);

        /** The hill, scaled to the bounds. */
        private final float[] mHill = new float[HILL.length];

        ErrorDrawable(@ColorInt int color) {
            mPaint.setColor(color);
            mLines.setColor(color);
            mLines.setStyle(Paint.Style.STROKE);
            mLines.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            // Rectangles and lines rather than a path, which Android 4.0's emulator leaves
            // undrawn.
            Rect bounds = getBounds();
            float unit = Math.min(bounds.width(), bounds.height()) * PLACEHOLDER_FRACTION / 24;
            float left = bounds.exactCenterX() - 12 * unit;
            float top = bounds.exactCenterY() - 12 * unit;
            // The frame, two units thick: its top, bottom, left and right sides.
            canvas.drawRect(left + 3 * unit, top + 5 * unit, left + 21 * unit, top + 7 * unit,
                    mPaint);
            canvas.drawRect(left + 3 * unit, top + 17 * unit, left + 21 * unit, top + 19 * unit,
                    mPaint);
            canvas.drawRect(left + 3 * unit, top + 7 * unit, left + 5 * unit, top + 17 * unit,
                    mPaint);
            canvas.drawRect(left + 19 * unit, top + 7 * unit, left + 21 * unit, top + 17 * unit,
                    mPaint);
            for (int i = 0; i < HILL.length; i += 2) {
                mHill[i] = left + HILL[i] * unit;
                mHill[i + 1] = top + HILL[i + 1] * unit;
            }
            mLines.setStrokeWidth(1.5f * unit);
            canvas.drawLines(mHill, mLines);
            // The line across, from the top left corner to the bottom right.
            mLines.setStrokeWidth(2 * unit);
            canvas.drawLine(left + 3 * unit, top + 3 * unit, left + 21 * unit, top + 21 * unit,
                    mLines);
        }

        @Override
        public void setAlpha(int alpha) {
            mPaint.setAlpha(alpha);
            mLines.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter filter) {
            mPaint.setColorFilter(filter);
            mLines.setColorFilter(filter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
