package com.xlythe.view.camera;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.location.Location;
import android.media.AudioDeviceInfo;
import android.media.MediaActionSound;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.AnyThread;
import androidx.annotation.IntRange;
import androidx.annotation.MainThread;
import androidx.annotation.RawRes;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.util.Consumer;
import androidx.core.content.ContextCompat;

import com.xlythe.view.camera.ar.ArFrameData;
import com.xlythe.view.camera.gl.BackgroundBlur;
import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.stream.MotionPhotoRecorder;
import com.xlythe.view.camera.stream.VideoRecorder;
import com.xlythe.view.camera.text.TextRecognizer;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public abstract class ICameraModule {
    /** The shortest time between two readings handed to the view: four a second. */
    private static final long READINGS_INTERVAL_MILLIS = 250;

    public static final String TAG = CameraView.TAG;
    public static final boolean DEBUG = CameraView.DEBUG;
    /** Maximum wait for a backend to detach a custom encoder surface on the main thread. */
    private static final long SURFACE_DETACH_TIMEOUT_SECONDS = 2;

    /** The location role that says a video was recorded there, rather than that it shows it. */
    private static final String LOCATION_ROLE_SHOOTING = "0";

    /** Owning CameraView used for view state and callbacks. */
    private final CameraView mView;
    /** Requested image and video quality. */
    private CameraView.Quality mQuality = CameraView.Quality.HIGH;

    /** JPEG compression for still captures. See {@link #setPictureQuality}. */
    private int mPictureQuality = DEFAULT_PICTURE_QUALITY;
    /** Requested maximum video duration in milliseconds. */
    private long mMaxVideoDuration = CameraView.INDEFINITE_VIDEO_DURATION;
    /** Requested maximum video size in bytes. */
    private long mMaxVideoSize = CameraView.INDEFINITE_VIDEO_SIZE;
    /** Requested still-image flash behavior. */
    private CameraView.Flash mFlash = CameraView.Flash.AUTO;
    /** Requested capture dynamic range. */
    private CameraView.DynamicRange mDynamicRange = CameraView.DynamicRange.SDR;
    /** The photo mode asked for. See {@link CameraView#setPhotoMode}. */
    @CameraView.PhotoMode
    private int mPhotoMode = CameraView.PhotoMode.NONE;
    /**
     * Whether the mode was asked for through the deprecated extension calls, which run it only
     * through the camera's own processing, as they always have: a camera without it takes
     * ordinary pictures rather than the library's.
     */
    private boolean mPhotoModeOwnOnly;
    /** Tells the view that a recording's recorder has started. Main thread. */
    private final Runnable mReportRecordingStarted = () -> getView().onRecordingStarted();
    /** Reconfigures the camera for the mode now asked for. Main thread. */
    private final Runnable mApplyPhotoMode = () -> {
        onPhotoModeChanged();
        applyBlurFallback();
    };
    /**
     * The pictures being taken in a photo mode the library processes one picture at a time,
     * with the mode each was asked for in, until each is saved. Guarded by itself.
     */
    private final Map<File, Integer> mPicturesToProcess = new HashMap<>();
    /** The burst a photo mode the library merges is taking, or null. Main thread. */
    @Nullable
    private Burst mMergeBurst;
    /** Whether the merge burst's first picture has yet to be exposed, which clicks once. */
    private boolean mMergeShutterPending;
    /** The library's own processing for the photo modes a camera has none of its own for. */
    private final PhotoModeProcessor mPhotoModeProcessor =
            new PhotoModeProcessor(FaceFinder.PLATFORM);
    /** Processing a test has in the library's place, or null for the library's own. */
    @Nullable
    private static volatile PhotoModeProcessor sPhotoModeProcessorForTesting;
    /** Numbers the folders merge bursts write into, so no two share one. */
    private static final AtomicInteger MERGE_FOLDERS = new AtomicInteger();
    /**
     * Asks which photo modes the cameras run themselves, off the main thread: a question can wait
     * on the phone maker's extension service, which some phones answer slowly or never. A thread
     * for each question at once, so one that never returns holds up no other.
     */
    private static final ExecutorService PHOTO_MODE_QUESTIONS =
            Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "CameraView-PhotoModes");
                thread.setDaemon(true);
                return thread;
            });
    /** Runs the library's photo mode processing, one picture at a time, off the main thread. */
    private static final ExecutorService PHOTO_MODE_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "CameraView-PhotoMode");
                thread.setDaemon(true);
                return thread;
            });
    /**
     * Blurs the background through the segmenter, in place of the caller's renderer, while
     * background blur is on a camera without a blur of its own; null otherwise. Main thread.
     */
    @Nullable
    private BackgroundBlur mBlurFallback;
    /**
     * Whether background blur goes through the segmenter even on a camera with a blur of its
     * own, so a device test can compare the two on one phone.
     */
    private static volatile boolean sBlurFallbackForced;
    /**
     * The streams attached through {@link #getCanvas()} and not yet detached: frames for analysis
     * or an encoder for a live stream. A photo mode refuses to start while any is.
     */
    private final Set<VideoRecorder.SurfaceProvider> mCallerStreams =
            Collections.synchronizedSet(new HashSet<VideoRecorder.SurfaceProvider>());
    /** Whether a steadied picture is requested, of the preview and of a recording alike. */
    private boolean mStabilizationEnabled;
    /**
     * How many times faster than it happened the next recording plays, where 1 records normally.
     * Read once when a recording starts. See {@link CameraView#setTimeLapseSpeed}.
     */
    private int mTimeLapseSpeed = 1;

    /** The stabilization mode picked, or null for the best available. Guarded by this. */
    @Nullable
    private CameraView.StabilizationMode mStabilizationMode;

    /**
     * How much the camera reduces noise. Volatile, as the sessions read it off the main thread.
     * See {@link CameraView.ProcessingLevel}.
     */
    private volatile CameraView.ProcessingLevel mNoiseReduction = CameraView.ProcessingLevel.AUTO;

    /**
     * How much the camera sharpens edges. Volatile, as the sessions read it off the main thread.
     * See {@link CameraView.ProcessingLevel}.
     */
    private volatile CameraView.ProcessingLevel mSharpening = CameraView.ProcessingLevel.AUTO;
    /** The lens picked, or null for the camera to switch lenses as it zooms. Guarded by this. */
    @Nullable
    private CameraLens mLens;
    /** Requested exposure compensation index. */
    private int mExposureCompensation;
    /**
     * Where the app asked the lens to focus, in diopters, or {@link CameraView#FOCUS_DISTANCE_AUTO}
     * for autofocus. See {@link CameraView#setFocusDistance}.
     */
    private float mFocusDistance = CameraView.FOCUS_DISTANCE_AUTO;
    /** The white balance preset asked for. See {@link CameraView#setWhiteBalance}. */
    private CameraView.WhiteBalance mWhiteBalance = CameraView.WhiteBalance.AUTO;
    /**
     * The colour temperature asked for, in kelvin, or {@link CameraView#COLOR_TEMPERATURE_AUTO}
     * for the preset. See {@link CameraView#setColorTemperature}.
     */
    private int mColorTemperature = CameraView.COLOR_TEMPERATURE_AUTO;
    /** The tint asked for with a colour temperature, from -50 to 50. */
    private int mColorTint;
    /** Whether auto-exposure and auto white balance are held where they settled. */
    private boolean mExposureLocked;
    /** Whether the app holds auto-exposure. See {@link CameraView#setExposureLocked}. */
    private boolean mAppExposureLocked;
    /** Whether the app holds auto white balance. See {@link CameraView#setWhiteBalanceLocked}. */
    private boolean mAppWhiteBalanceLocked;
    /** Whether the app holds focus. See {@link CameraView#setFocusLocked}. */
    private boolean mAppFocusLocked;
    /** Whether a long press holds exposure and focus until the next tap. */
    private boolean mLongPressLocked;
    /** How auto-exposure meters the scene. See {@link CameraView#setMetering}. */
    @NonNull private CameraView.Metering mMetering = CameraView.Metering.MATRIX;
    /** The ISO the app asked for, or {@link ManualExposure#AUTO_ISO}. */
    private int mIso = ManualExposure.AUTO_ISO;
    /** The exposure time the app asked for, in nanoseconds, or {@link ManualExposure#AUTO_TIME}. */
    private long mExposureTimeNanos = ManualExposure.AUTO_TIME;
    /** When the last readings went to the view, in uptime milliseconds. Main thread. */
    private long mLastReadingsMillis;
    /** The last readings that went to the view, or null. Main thread. */
    @Nullable private CameraReadings mLastReadings;
    /** Whether continuous torch illumination is requested. */
    private boolean mTorchEnabled;
    /** Whether low-light boost is requested. */
    private boolean mLowLightBoostEnabled;
    /**
     * How many frames a second the next recording is taken at for slow motion, or 0 to record
     * normally. Read once when a recording starts. See {@link CameraView#setSlowMotionFrameRate}.
     */
    private int mSlowMotionFrameRate;
    /**
     * How many frames a second the next recording is taken at, or 0 for the camera's own. Read
     * once when a recording starts. See {@link CameraView#setVideoFrameRate}.
     */
    private int mVideoFrameRate = CameraView.VIDEO_FRAME_RATE_AUTO;
    /** The codec the next recording is encoded with. See {@link CameraView#setVideoCodec}. */
    @NonNull private CameraView.VideoCodec mVideoCodec = CameraView.VideoCodec.AUTO;
    /**
     * The bit rate the next recording is encoded at, in bits a second, or 0 for the encoder's
     * own. See {@link CameraView#setVideoBitRate}.
     */
    private int mVideoBitRate = CameraView.VIDEO_BIT_RATE_AUTO;
    /** Whether recordings carry a timecode. See {@link CameraView#setTimecodeEnabled}. */
    private boolean mTimecodeEnabled;
    /**
     * The time of day the running recording's recorder started, in milliseconds since local
     * midnight, or -1 for none. Set on the thread that starts the recorder, read on the main.
     */
    private volatile long mRecorderStartedMillisOfDay = -1;
    /** Whether the camera's sounds are wanted. Set from any thread, read on the camera's. */
    private volatile boolean mShutterSoundEnabled = true;
    /** The click and recording tones, for a backend the platform plays none for. */
    private final CameraSounds mSounds = new CameraSounds();
    /** The sound of the burst being taken, or null while none is or it is silent. */
    @Nullable private BurstSound mBurstSound;
    /** How many pictures a second the last burst took, or 0 before one has taken two. */
    private float mMeasuredBurstRate;
    /** Listener receiving still-image terminal callbacks. */
    private CameraView.OnImageCapturedListener mOnImageCapturedListener;
    /** Listener receiving video terminal callbacks. */
    private CameraView.OnVideoCapturedListener mOnVideoCapturedListener;

    /** Whether pictures and videos should match the preview aspect ratio. */
    private boolean mMatchPreviewAspectRatio = true;

    /** The shape pictures and recordings are taken in. See {@link CameraView.AspectRatio}. */
    private CameraView.AspectRatio mAspectRatio = CameraView.AspectRatio.AUTO;

    /** Whether pictures are asked to carry a clip. See {@link #setMotionPhotoEnabled}. */
    private boolean mMotionPhotoEnabled;

    /**
     * The encoder a backend feeds for motion photos, or null while none is. Only ever a
     * {@link MotionPhotoRecorder}, which needs API 21; held as an Object so that nothing on older
     * releases loads the class. Touched on the main thread only.
     */
    @Nullable
    private Object mMotionPhotoRecorder;

    /** Holds each picture back until its clip is written into it. */
    @Nullable
    private MotionPhotos mMotionPhotos;

    /**
     * Carries the preview between the transforms of the sessions before and after a recording
     * starts or stops. Touched on the main thread only.
     */
    private final PreviewTransition mPreviewTransition;

    /**
     * Writes captures' ambient conditions one at a time, in order, on a thread that ends when
     * idle.
     */
    private final Executor mAmbientWriter = new ThreadPoolExecutor(
            0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());

    /** How many captures are waiting on {@link #mAmbientWriter} to be handed on. */
    private final AtomicInteger mPendingAmbientWrites = new AtomicInteger();

    /** Hands captures on once their conditions are written. */
    private final Handler mAmbientHandOff = new Handler(Looper.getMainLooper());

    /**
     * The files of the pictures being taken as HEIF, by path. Each is written as the camera's
     * JPEG, then rewritten as it is handed over. Marked as the picture is taken, so changing the
     * format meanwhile doesn't change it. Touched on the main thread only.
     */
    private final Set<String> mHeifPictures = new HashSet<>();

    /**
     * The sound of the recording under way, recorded apart from its picture because the
     * backend's recorder can't give it what the app asked, or null for a recording whose
     * recorder records its own sound.
     */
    @Nullable
    private volatile ProAudioRecorder mOwnSound;

    /** How many captures' attitudes are kept at most: more than are ever in flight at once. */
    private static final int MAX_CAPTURE_ATTITUDES = 16;

    /**
     * The way the device pointed as each capture started, by the file it is written to, until
     * it is handed on. A capture that fails leaves its own behind, so only the latest few are
     * kept. Guarded by itself.
     */
    private final Map<File, CameraAttitude.Reading> mCaptureAttitudes = new LinkedHashMap<>();

    public ICameraModule(CameraView view) {
        mView = view;
        mPreviewTransition = new PreviewTransition(view::setTransform,
                view.getResources().getInteger(android.R.integer.config_shortAnimTime));
    }

    public Context getContext() {
        return mView.getContext();
    }

    public CameraView getView() {
        return mView;
    }

    public int getWidth() {
        return mView.getWidth();
    }

    public int getHeight() {
        return mView.getHeight();
    }

    /**
     * Where to tag a capture, or null when that is unknown or the app holds no location
     * permission.
     *
     * <p>Never waits for a fix, so a capture can ask from whichever thread it finishes on.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @Nullable
    public final Location getLocation() {
        return mView.getCaptureLocation();
    }

    /**
     * The conditions to record with a capture, from whichever ambient sensors the device has,
     * or null when it has none or none has reported.
     *
     * <p>Never waits for a reading, so a capture can ask from whichever thread it finishes on.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @Nullable
    public final AmbientConditions getAmbientConditions() {
        return mView.getAmbientSensors().getConditions();
    }

    /**
     * Notes the way the device points as a capture into this file starts, which is what it
     * records rather than the way it points by the time it is handed on: the shutter fires at
     * once, and the device is often lowered straight after.
     */
    @MainThread
    void noteCaptureStarting(@Nullable File file) {
        if (file == null) {
            return;
        }
        CameraAttitude.Reading attitude = readAttitude();
        synchronized (mCaptureAttitudes) {
            mCaptureAttitudes.remove(file);
            if (attitude != null) {
                mCaptureAttitudes.put(file, attitude);
            }
            Iterator<File> eldest = mCaptureAttitudes.keySet().iterator();
            while (mCaptureAttitudes.size() > MAX_CAPTURE_ATTITUDES) {
                eldest.next();
                eldest.remove();
            }
        }
    }

    /**
     * The way the device pointed as the capture into this file started, or the way it points now
     * for a capture that did not start through the view, or null when that is not known.
     */
    @Nullable
    private CameraAttitude.Reading attitudeOf(@Nullable File file) {
        if (file != null) {
            synchronized (mCaptureAttitudes) {
                if (mCaptureAttitudes.containsKey(file)) {
                    return mCaptureAttitudes.remove(file);
                }
            }
        }
        return readAttitude();
    }

    /**
     * The way the active lens points now, or null when gravity is not known or the lens is not
     * built into the device, so the device's sensors say nothing of it.
     */
    @Nullable
    private CameraAttitude.Reading readAttitude() {
        CameraAttitude attitude = mView.getCameraAttitude();
        // Before asking the backend about its lens, which a device without the sensors never
        // needs to.
        if (!attitude.hasGravity()) {
            return null;
        }
        try {
            if (!isLensInDevice()) {
                return null;
            }
            return attitude.read(isUsingFrontFacingCamera(), getDisplayRotation(),
                    getLocation());
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to tell which way the lens points", e);
            return null;
        }
    }

    /**
     * Whether the active lens is built into the device, so that the device's own sensors say
     * which way it points. True here; a backend that can open a camera plugged into the device
     * says otherwise for it.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected boolean isLensInDevice() {
        return true;
    }

    protected void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {

    }

    protected void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {

    }

    /**
     * Runs once the camera last closed no longer draws into anything it was handed, which is
     * when the view it showed in may let go of its texture. Most cameras stop drawing as they
     * close.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected void runOnceClosed(@NonNull Runnable closed) {
        closed.run();
    }

    /**
     * Detaches a custom surface, then runs {@code released} once the camera no longer fills it,
     * which is when its owner may close it. Most cameras stop with the detach.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected void detachSurface(@NonNull VideoRecorder.SurfaceProvider surfaceProvider,
            @NonNull Runnable released) {
        detachSurface(surfaceProvider);
        released.run();
    }

    /**
     * Asks for pictures to carry the moments around the shutter as a clip, written into the JPEG
     * as a motion photo. A backend that can feed an encoder says so in
     * {@link #isMotionPhotoSupported}, and is told of a change in {@link #onMotionPhotoChanged}.
     */
    @MainThread
    public void setMotionPhotoEnabled(boolean enabled) {
        if (mMotionPhotoEnabled == enabled) {
            return;
        }
        mMotionPhotoEnabled = enabled;
        if (!enabled) {
            releaseMotionPhotoRecorder();
        }
        onMotionPhotoChanged();
    }

    /** Whether motion photos were asked for, whether or not this camera can take them. */
    public boolean isMotionPhotoEnabled() {
        return mMotionPhotoEnabled;
    }

    /** Whether this camera can feed an encoder beside its preview and its still. */
    public boolean isMotionPhotoSupported() {
        return false;
    }

    /**
     * Called when motion photos are turned on or off, for a backend to rebuild its outputs around
     * {@link #getMotionPhotoRecorder}. A recording keeps the outputs it started with.
     */
    @MainThread
    protected void onMotionPhotoChanged() {}

    /**
     * The encoder to feed with every preview frame, or null when pictures are not to carry a clip
     * now. A backend asks each time it builds its outputs.
     *
     * <p>A motion photo is a JPEG, a picture first and a clip second, so the clip gives way: in
     * another picture format, while frames are drawn, and in a photo mode, there is none,
     * and the encoder stops until there is one again.</p>
     */
    @RequiresApi(21)
    @MainThread
    @Nullable
    protected final MotionPhotoRecorder getMotionPhotoRecorder() {
        if (!mMotionPhotoEnabled || !isMotionPhotoSupported() || !takesMotionPhotos()) {
            releaseMotionPhotoRecorder();
            return null;
        }
        if (mMotionPhotoRecorder == null) {
            mMotionPhotoRecorder = new MotionPhotoRecorder();
        }
        return (MotionPhotoRecorder) mMotionPhotoRecorder;
    }

    /** Whether the settings other than the switch itself leave room for a clip. */
    private boolean takesMotionPhotos() {
        return getPictureFormat() == CameraView.PictureFormat.JPEG && !isDrawingFrames()
                && !isPhotoModeOn();
    }

    /**
     * Stops the motion photo encoder, as the camera closes. A picture whose clip is still being
     * cut gets the frames already in.
     */
    @MainThread
    void releaseMotionPhotoRecorder() {
        Object recorder = mMotionPhotoRecorder;
        mMotionPhotoRecorder = null;
        if (recorder != null && Build.VERSION.SDK_INT >= 21) {
            ((MotionPhotoRecorder) recorder).release();
        }
    }

    /**
     * Whether a picture is drawn from the next frame the camera delivers once it is asked for, so
     * the camera has to keep running until that frame comes: frozen first, as a still's preview
     * is, it never would.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected boolean drawsPictureFromNextFrame() {
        return false;
    }

    /**
     * Starts the clip of a picture about to be taken into a file, if frames are being fed.
     *
     * @return whether the picture will be a motion photo, which holds it back about a second
     */
    @MainThread
    boolean beginMotionPhoto(@NonNull File file) {
        if (!mMotionPhotoEnabled || Build.VERSION.SDK_INT < 21 || isRecording()
                || !takesMotionPhotos()) {
            return false;
        }
        Object recorder = mMotionPhotoRecorder;
        if (recorder == null) {
            Log.w(TAG, "Nothing is feeding the motion photo encoder, so this picture has no clip");
            return false;
        }
        boolean begun = motionPhotos().begin(file, clipSource((MotionPhotoRecorder) recorder));
        if (!begun) {
            Log.w(TAG, "No frames reached the motion photo encoder in the last second, so this"
                    + " picture has no clip");
        }
        return begun;
    }

    /**
     * Notes the format of a picture about to be taken into a file: one taken as HEIF is
     * rewritten from the camera's JPEG once it is written.
     */
    @MainThread
    void beginPicture(@NonNull File file) {
        if (getPictureFormat() == CameraView.PictureFormat.HEIF
                && isPictureFormatSupported(CameraView.PictureFormat.HEIF)) {
            mHeifPictures.add(file.getPath());
        } else {
            // A file named again, as takePicture(File) may be, is a new picture.
            mHeifPictures.remove(file.getPath());
        }
    }

    @NonNull
    private MotionPhotos motionPhotos() {
        if (mMotionPhotos == null) {
            mMotionPhotos = new MotionPhotos(getContext().getCacheDir());
        }
        return mMotionPhotos;
    }

    /** The recorder, as the clips {@link MotionPhotos} asks for. */
    @RequiresApi(21)
    @NonNull
    private static MotionPhotos.ClipSource clipSource(@NonNull MotionPhotoRecorder recorder) {
        return listener -> {
            MotionPhotoRecorder.Capture capture = recorder.capture(
                    clip -> listener.onClip(clip == null ? null : new MotionPhotos.ClipFile() {
                        @Override
                        public long getPresentationTimestampUs() {
                            return clip.getPresentationTimestampUs();
                        }

                        @Override
                        public void writeTo(@NonNull File mp4) throws IOException {
                            clip.writeTo(mp4, MotionPhotoWriter.METADATA_TRACK_MIME,
                                    MotionPhotoWriter.metadataTrackSample(
                                            clip.getPresentationTimestampUs()));
                        }
                    }));
            return capture == null ? null : capture::cancel;
        };
    }

    protected boolean startBarcodeScanner(
            CameraView.BarcodeDetectorListener listener,
            @Barcode.Format int format,
            @Barcode.Format int... formats) {
        return false;
    }

    protected void stopBarcodeScanner() {}

    /**
     * Recognises text in an analysis stream of the backend's own, for a backend whose frames are
     * not read through a {@link FrameStream}.
     *
     * @return whether the backend took it on; false has CameraView read frames itself
     */
    protected boolean startTextRecognizer(CameraView.TextRecognitionListener listener,
            @TextRecognizer.Script int script) {
        return false;
    }

    /** Stops what {@link #startTextRecognizer} started, and releases the model. */
    protected void stopTextRecognizer() {}

    /** Receives preview frames as the original camera API delivers them. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public interface PreviewFrameListener {
        /**
         * Called on the main thread with each preview frame.
         *
         * @param nv21 the frame, which the listener may read until it runs {@code release}
         * @param rotationDegrees the clockwise turn that stands the frame upright
         * @param frontFacing whether the frame came from a lens facing the user
         * @param release run once, on any thread, when the listener no longer reads
         *     {@code nv21}: straight away for a frame it skips. The camera writes later frames
         *     into the same bytes after that.
         */
        @UiThread
        void onPreviewFrame(@NonNull byte[] nv21, int width, int height, int rotationDegrees,
                boolean frontFacing, @NonNull Runnable release);
    }

    /**
     * Hands every preview frame to a listener as NV21 bytes, or stops when given null.
     *
     * <p>For a backend whose frames cannot reach an ImageReader, which is how a sweep reads the
     * original camera API. Backends built on camera2 hand out a surface instead, and say no.</p>
     *
     * @return whether frames will be delivered
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected boolean setPreviewFrameListener(@Nullable PreviewFrameListener listener) {
        return false;
    }

    /**
     * Starts handing frames to a segmenter, which reports each mask to {@code listener}.
     *
     * @return whether it started. False where this camera cannot segment.
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    protected boolean startSegmentation(CameraView.SegmentationListener listener) {
        return false;
    }

    /**
     * Starts the segmenter for the library's own background blur, on a camera that is open, which
     * took the camera permission, as {@link #open()} does: a backend that segments takes it here
     * through {@link #startSegmentation}.
     *
     * @return whether it started
     */
    protected boolean startBlurSegmentation(@NonNull CameraView.SegmentationListener listener) {
        return false;
    }

    /** Stops handing frames to a segmenter and releases the model. */
    protected void stopSegmentation() {}

    /**
     * Starts handing frames to a face tracker until {@link #stopFaceTracking}, starting again
     * whenever the camera reopens or switches lens. The tracker stays the caller's to close.
     *
     * @return whether it started. False where this camera cannot hand out frames.
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    protected boolean startFaceTracking(@NonNull FaceTracker tracker) {
        return false;
    }

    /** Stops handing frames to the face tracker. */
    protected void stopFaceTracking() {}
    public VideoRecorder.Canvas getCanvas() {
        return canvas(true /* counted */);
    }

    /**
     * {@link #getCanvas()} for the library's own frames, such as the segmenter's, which a photo
     * mode does not wait on because the library stops them itself.
     */
    protected final VideoRecorder.Canvas getLibraryCanvas() {
        return canvas(false /* counted */);
    }

    /** Whether a caller has a stream attached, which a photo mode may not start beside. */
    @AnyThread
    final boolean hasCallerStreams() {
        return !mCallerStreams.isEmpty();
    }

    /**
     * @param counted whether the streams attached through it are the caller's, which
     *     {@link #hasCallerStreams()} reports. Counted as they are attached rather than once the
     *     main thread gets to them, so a mode set on the next line already sees the stream.
     */
    private VideoRecorder.Canvas canvas(boolean counted) {
        return new VideoRecorder.Canvas() {
            /**
             * Surfaces whose attach is waiting on the main thread. One detached before its attach
             * runs is never attached: the stream that would fill it has stopped, and attaching it
             * would hold the main thread until the wait for its surface gave up, then fail the
             * session and with it the camera.
             */
            private final Set<VideoRecorder.SurfaceProvider> mPendingAttaches = new HashSet<>();

            @Override
            public void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
                if (counted) {
                    mCallerStreams.add(surfaceProvider);
                }
                synchronized (mPendingAttaches) {
                    mPendingAttaches.add(surfaceProvider);
                }
                new Handler(Looper.getMainLooper()).post(() -> afterPictures(() -> {
                    synchronized (mPendingAttaches) {
                        if (!mPendingAttaches.remove(surfaceProvider)) {
                            return;
                        }
                    }
                    ICameraModule.this.attachSurface(surfaceProvider);
                }));
            }

            @Override
            public void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
                if (counted) {
                    mCallerStreams.remove(surfaceProvider);
                }
                synchronized (mPendingAttaches) {
                    if (mPendingAttaches.remove(surfaceProvider)) {
                        return;
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    // The main thread cannot wait on itself for the camera to let go.
                    ICameraModule.this.detachSurface(surfaceProvider, () -> {});
                    return;
                }
                CountDownLatch detached = new CountDownLatch(1);
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        ICameraModule.this.detachSurface(surfaceProvider, detached::countDown);
                    } catch (RuntimeException error) {
                        detached.countDown();
                        throw error;
                    }
                });
                // The caller closes the surface once this returns, so it waits out an interrupt
                // too: a stream stopping interrupts its own thread, and returning early let the
                // camera fill a surface that had been closed. The interrupt is kept for after.
                long deadline = SystemClock.elapsedRealtime()
                        + TimeUnit.SECONDS.toMillis(SURFACE_DETACH_TIMEOUT_SECONDS);
                boolean interrupted = false;
                while (true) {
                    try {
                        long left = deadline - SystemClock.elapsedRealtime();
                        if (left <= 0 || !detached.await(left, TimeUnit.MILLISECONDS)) {
                            Log.w(TAG, "Timed out detaching custom camera surface");
                        }
                        break;
                    } catch (InterruptedException error) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    public int getDisplayRotation() {
        return mView.getDisplayRotation();
    }

    public SurfaceTexture getSurfaceTexture() {
        return mView.getSurfaceTexture();
    }

    /**
     * Sizes the preview's buffers for the stream this backend writes into them, and keeps that
     * size when the view is resized, which would otherwise reset it to the view's size.
     *
     * @param owner the stream writing at this size, which alone can let it go again with
     *     {@link #clearPreviewBufferSize}
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected final void setPreviewBufferSize(@NonNull Object owner,
            @NonNull SurfaceTexture texture, int width, int height) {
        mView.setPreviewBufferSize(owner, texture, width, height);
    }

    /** Stops keeping the preview's buffers at {@code owner}'s size, once it no longer streams. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected final void clearPreviewBufferSize(@NonNull Object owner) {
        mView.clearPreviewBufferSize(owner);
    }

    protected Matrix getTransform(Matrix matrix) {
        return mView.getTransform(matrix);
    }

    /**
     * Shows a preview stream that carries HDR, drawn on the TextureView behind
     * {@link #getSurfaceTexture()}, as HDR where the display can.
     */
    @MainThread
    @NonNull
    protected final HdrStreams getHdrStreams() {
        return mView.getHdrStreams();
    }

    protected void setTransform(Matrix matrix) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mView.post(() -> setTransform(matrix));
        } else {
            mPreviewTransition.set(matrix);
        }
    }

    /**
     * Shows the preview through a transform made for a camera buffer of the given size.
     *
     * <p>Like {@link #setTransform}, except that the transform of a session rebuilt to start or
     * stop recording, announced with {@link #expectPreviewTransition}, is reached without the
     * preview jumping. See {@link PreviewTransition}.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected void setPreviewTransform(@NonNull Matrix matrix, int bufferWidth, int bufferHeight) {
        setPreviewTransform(matrix, null, bufferWidth, bufferHeight);
    }

    /**
     * Shows the preview through a transform made for a camera buffer of the given size.
     *
     * @param equivalent the transform that shows, on this buffer, what the preview shows now,
     *     when this buffer is another size than the one before it; null when that is not known
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected void setPreviewTransform(@NonNull Matrix matrix, @Nullable Matrix equivalent,
            int bufferWidth, int bufferHeight) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mView.post(() -> setPreviewTransform(matrix, equivalent, bufferWidth, bufferHeight));
        } else {
            mPreviewTransition.show(matrix, equivalent, bufferWidth, bufferHeight,
                    mView.getWidth(), mView.getHeight());
        }
    }

    /**
     * Says that the next preview transform comes from a session rebuilt to start or stop
     * recording, so that it is held or glided to rather than snapped to.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected void expectPreviewTransition() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mView.post(this::expectPreviewTransition);
        } else {
            mPreviewTransition.expect();
        }
    }

    /*
     * Opens the camera and starts displaying a preview. You are in charge of checking if the
     * phone has PackageManager.FEATURE_CAMERA_ANY and, if you are targeting Android M+, that the
     * phone has granted Manifest.permission.CAMERA. The microphone belongs to
     * startRecording(File), not here.
     */
    public abstract void open();

    /**
     * Closes the camera, without losing a capture the camera has already started.
     *
     * <p>A close is not the user cancelling: it is an activity pausing, an app switch, or a lens
     * toggle, any of which can land a moment after the shutter button. So every backend draws the
     * same line, at the shutter:</p>
     *
     * <ul>
     *   <li>A picture whose shutter has fired, which is the moment {@link #onShutter} reports, is
     *       finished. The camera stays open, with its preview stopped, until the picture's frame
     *       arrives, and is then released; the picture is saved and reported as usual. A camera
     *       that never delivers the frame is given up on after
     *       {@link #FINISH_PICTURE_TIMEOUT_MILLIS}, and the picture fails.</li>
     *   <li>A picture whose shutter has not fired fails at once, through {@link #onImageFailed}.
     *       It may still be metering for its flash, and finishing it would mean firing the flash
     *       and holding the camera after the user has gone, for a frame the user never saw
     *       exposed. An app that heard onShutter therefore always hears about the picture.</li>
     *   <li>A recording is stopped and finalized before the camera goes, and reported as usual.
     *   </li>
     * </ul>
     *
     * <p>Opening again while a picture finishes takes effect once the picture is in, since the
     * camera it would open may be the one still finishing.</p>
     */
    public abstract void close();

    /**
     * How long a closed camera keeps waiting for a picture it has already exposed.
     *
     * <p>A frame normally arrives within a second of its shutter, so this only bounds a camera
     * that has stopped answering, which would otherwise hold the device open indefinitely.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected static final long FINISH_PICTURE_TIMEOUT_MILLIS = 10_000;

    /**
     * Takes a picture. Set a OnImageCapturedListener to be
     * notified of when the picture has finished saving.
     */
    public abstract void takePicture(File file);

    /**
     * Pictures {@link #requestPicture} asked for that haven't been reported yet. Main thread
     * only.
     */
    private int mPicturesInFlight;

    /**
     * The longest a stream waits to be attached for a picture never reported: a picture is
     * reported within a second or two, and the stream gives up on its surface after ten.
     */
    private static final long PICTURE_HOLD_MILLIS = 5000;

    /**
     * Streams waiting to be attached until the pictures in flight are reported. Main thread
     * only.
     */
    private final List<Runnable> mWaitingForPictures = new ArrayList<>();

    /** Where the wait for pictures is timed. */
    private final Handler mPicturesHandler = new Handler(Looper.getMainLooper());

    /** Lets the streams waiting for pictures go ahead, for pictures never reported. */
    private final Runnable mPicturesTimeout = this::runWaitingForPictures;

    /**
     * Takes a picture as {@link #capturePicture} does, for the view, counting it until it is
     * reported, so that a stream coming or going meanwhile waits for it.
     */
    @MainThread
    final void requestPicture(File file) {
        mPicturesInFlight++;
        capturePicture(file);
    }

    /**
     * Takes a picture in the photo mode that is on: through {@link #takePicture} where the camera
     * runs the mode itself or none is on; as a burst the library merges for its own night, HDR
     * and auto; and as one picture the library processes as it is saved for its own face retouch
     * and background blur.
     */
    @MainThread
    final void capturePicture(@NonNull File file) {
        int photoMode = getProcessedPhotoMode();
        if (photoMode != CameraView.PhotoMode.NONE && PhotoModeProcessor.takesBurst(photoMode)) {
            takeMergedPicture(file, photoMode);
            return;
        }
        synchronized (mPicturesToProcess) {
            // Also forgets a file an earlier picture in a mode failed to be written to.
            if (photoMode != CameraView.PhotoMode.NONE) {
                mPicturesToProcess.put(file, photoMode);
            } else {
                mPicturesToProcess.remove(file);
            }
        }
        takePicture(file);
    }

    /**
     * Attaches a stream now, or once the pictures in flight are reported. Attaching rebuilds a
     * camera2 session or rebinds CameraX's use cases, which would cut a picture being taken
     * short, and a stream such as detections' can arrive just after a picture was asked for.
     * A picture never reported holds it back no longer than {@link #PICTURE_HOLD_MILLIS}.
     *
     * <p>A stream going doesn't wait: its frames back up in the camera until its reader is
     * read or let go, and a picture can queue behind them.</p>
     */
    @MainThread
    private void afterPictures(@NonNull Runnable change) {
        if (mPicturesInFlight == 0) {
            change.run();
            return;
        }
        mWaitingForPictures.add(change);
        mPicturesHandler.removeCallbacks(mPicturesTimeout);
        mPicturesHandler.postDelayed(mPicturesTimeout, PICTURE_HOLD_MILLIS);
    }

    /** Notes a picture reported, saved or failed, on whichever thread the backend reports it. */
    @AnyThread
    private void onPictureReported() {
        mPicturesHandler.post(() -> {
            if (mPicturesInFlight > 0) {
                mPicturesInFlight--;
            }
            if (mPicturesInFlight == 0) {
                runWaitingForPictures();
            }
        });
    }

    /** Runs the streams' changes that were waiting for pictures, in the order they came. */
    @MainThread
    private void runWaitingForPictures() {
        mPicturesHandler.removeCallbacks(mPicturesTimeout);
        List<Runnable> waiting = new ArrayList<>(mWaitingForPictures);
        mWaitingForPictures.clear();
        for (Runnable change : waiting) {
            change.run();
        }
    }

    /**
     * Takes a burst for a photo mode the library merges, and merges it into the picture, which is
     * reported as one taken by {@link #takePicture} is. It clicks once, as its first frame is
     * exposed, and the frames go once merged.
     */
    @MainThread
    private void takeMergedPicture(@NonNull File file, @CameraView.PhotoMode int photoMode) {
        if (mMergeBurst != null) {
            Log.w(TAG, "Cannot take a picture while the last one's frames are being taken");
            onImageFailed(new CameraError.Cancelled(
                    "The last picture's frames are still being taken"));
            return;
        }
        File directory = new File(getContext().getCacheDir(),
                "photo-mode-" + SystemClock.elapsedRealtime() + "-"
                        + MERGE_FOLDERS.incrementAndGet());
        if (!directory.isDirectory() && !directory.mkdirs()) {
            Log.w(TAG, "Could not make a folder for the photo mode's frames");
            onImageFailed(CameraErrors.writeFailed(
                    "Could not make a folder for the photo mode's frames", directory, null));
            return;
        }
        List<File> frames = new ArrayList<>();
        int quality = getPictureQuality();
        Burst burst = new Burst(directory, "frame", PhotoModeProcessor.frameCount(photoMode),
                new Burst.Callback() {
                    @Override
                    public void onPictureTaken(@NonNull File frame) {
                        frames.add(frame);
                    }

                    @Override
                    public void onBurstFinished() {
                        mMergeBurst = null;
                        mMergeShutterPending = false;
                        if (frames.isEmpty()) {
                            deleteFrames(directory);
                            onImageFailed(new CameraError.Unknown(
                                    "The photo mode's frames could not be taken"));
                            return;
                        }
                        // Made here, on the main thread, where each of them runs.
                        Runnable delivered = () -> showImageConfirmation(file);
                        Runnable failed = () -> onImageFailed(new CameraError.Unknown(
                                "The photo mode's frames could not be merged"));
                        PHOTO_MODE_EXECUTOR.execute(() -> {
                            boolean merged = photoModeProcessor().merge(frames, file, photoMode,
                                    quality);
                            deleteFrames(directory);
                            onMainThread(merged ? delivered : failed);
                        });
                    }
                });
        mMergeBurst = burst;
        mMergeShutterPending = true;
        startBurst(burst);
    }

    /** Deletes a merge burst's folder and the frames in it. */
    @AnyThread
    private static void deleteFrames(@NonNull File directory) {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File frame : files) {
                if (!frame.delete()) {
                    Log.w(TAG, "Failed to clean up " + frame);
                }
            }
        }
        if (!directory.delete()) {
            Log.w(TAG, "Failed to clean up " + directory);
        }
    }

    /**
     * Whether {@link #capturePicture} takes a burst for the photo mode that is on, which the
     * camera has to be running for, rather than one picture.
     */
    @AnyThread
    final boolean capturesBurst() {
        return PhotoModeProcessor.takesBurst(getProcessedPhotoMode());
    }

    /**
     * Informs the CameraView to pause and show the taken photo
     */
    public void showImageConfirmation(File file) {
        showImageConfirmation(file, Collections.singletonList(file));
    }

    /**
     * Shows a photo that wrote more than one file, as RAW_JPEG writes a JPEG and a DNG.
     *
     * @param file the file the photo is reported as
     * @param files every file the photo wrote, in the order they are filed in the gallery
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void showImageConfirmation(@NonNull File file, @NonNull List<File> files) {
        onPictureReported();
        Integer photoMode = removePictureToProcess(file);
        if (photoMode != null && files.size() == 1) {
            // The library's own processing for the mode, before anything else is written in.
            int quality = getPictureQuality();
            // Made here, on the main thread, where it runs.
            Runnable delivered = () -> deliverPicture(file, files);
            PHOTO_MODE_EXECUTOR.execute(() -> {
                if (!photoModeProcessor().process(file, photoMode, quality)) {
                    Log.w(TAG, "The picture is kept as it was taken, without its photo mode");
                }
                onMainThread(delivered);
            });
            return;
        }
        deliverPicture(file, files);
    }

    /** The mode a picture was asked for in, if the library is to process it, which it forgets. */
    @AnyThread
    @Nullable
    private Integer removePictureToProcess(@NonNull File file) {
        synchronized (mPicturesToProcess) {
            return mPicturesToProcess.remove(file);
        }
    }

    /** Writes in the ambient conditions and a motion photo's clip, and shows the picture. */
    @MainThread
    private void deliverPicture(@NonNull File file, @NonNull List<File> files) {
        File heif = mHeifPictures.remove(file.getPath()) ? file : null;
        // Before a motion photo's clip goes on the end, so the picture is rewritten without it.
        attachAmbientConditions(file, files, heif, () -> {
            MotionPhotos motionPhotos = mMotionPhotos;
            if (motionPhotos != null
                    && motionPhotos.finish(file, () -> mView.showImageConfirmation(file, files))) {
                return;
            }
            mView.showImageConfirmation(file, files);
        });
    }

    /**
     * Reports a picture that failed, for no reason the backend could name.
     *
     * @deprecated Say why, with {@link #onImageFailed(CameraError)}.
     */
    @Deprecated
    public void onImageFailed() {
        onImageFailed(new CameraError.Unknown("The picture failed"));
    }

    /** Reports a picture that failed, and why, which the app is told as a {@link CameraError}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void onImageFailed(@NonNull CameraError error) {
        onPictureReported();
        // A picture that failed is not processed; a later one may have its name.
        synchronized (mPicturesToProcess) {
            mPicturesToProcess.clear();
        }
        MotionPhotos motionPhotos = mMotionPhotos;
        if (motionPhotos != null) {
            motionPhotos.fail();
        }
        mView.onImageFailed(error);
    }

    /**
     * The error for a capture asked of a camera that is not open: the missing camera permission,
     * why the camera failed, or that the capture was called off while it is closed or opening.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public CameraError notOpenError(@NonNull String message) {
        return mView.notOpenError(message);
    }

    /** Called as a picture is exposed: the click plays, and the listener hears of it. */
    public void onShutter() {
        if (playsOwnClick()) {
            mSounds.play(getContext(), MediaActionSound.SHUTTER_CLICK, mShutterSoundEnabled);
        }
        mView.onShutter();
    }

    /**
     * Called as each picture of a burst is exposed. No picture clicks: the burst's own sound
     * starts with the first, and the image listener is not told, since the burst reports its own.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void onBurstShutter() {
        if (mMergeBurst != null) {
            // A photo mode's frames are one picture, which clicks once, where the platform
            // does not click each frame itself.
            if (mMergeShutterPending) {
                mMergeShutterPending = false;
                if (!platformClicksBurstPictures()) {
                    mSounds.play(getContext(), MediaActionSound.SHUTTER_CLICK,
                            mShutterSoundEnabled);
                }
                mView.onShutter();
            }
            return;
        }
        noteBurstCamera();
        BurstSound sound = mBurstSound;
        if (sound != null) {
            sound.onPictureExposed();
        }
    }

    /**
     * Takes a burst, with its sound where the shutter sound is on or required: a click looped at
     * the burst's rate while it runs, and a tone once it ends. The rate is the last burst's, or
     * what the camera reports, or 10 a second.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void takeBurst(@NonNull Burst burst) {
        boolean required = CameraSounds.isRequired();
        if (mShutterSoundEnabled || required) {
            float rate = mMeasuredBurstRate > 0 ? mMeasuredBurstRate : getReportedBurstRate();
            BurstSound sound = new BurstSound(burst, required, this::platformClicksBurstPictures,
                    BurstSound.framePeriodMillis(rate), measured -> mMeasuredBurstRate = measured);
            mBurstSound = sound;
            burst.whenFinished(() -> {
                if (mBurstSound == sound) {
                    mBurstSound = null;
                }
            });
        }
        // The readings over each picture's exposure arrive after it, so they are kept a while,
        // and each picture keeps those over its exposure before the app hears of it.
        MotionHistory history = motionHistory();
        history.hold();
        burst.whenFinished(history::release);
        burst.setFinisher(this::pictureMotionWriter);
        noteBurstCamera();
        startBurst(burst);
    }

    /**
     * The camera a burst is taken through, as its pictures are exposed: its sensor orientation,
     * whether it faces the same way as the screen (1) or not (0), and how far its picture turns
     * clockwise to stand upright, unmirrored, with the screen as it is. Asked on the main thread,
     * as the burst starts and as each picture is exposed, and read as the camera reports each
     * picture's exposure, from any thread.
     */
    @Nullable
    private volatile int[] mBurstCamera;

    /** Notes the camera a burst is taken through, and how the screen is turned now. */
    @MainThread
    void noteBurstCamera() {
        boolean front = isUsingFrontFacingCamera();
        int sensorOrientation = getSensorOrientation();
        mBurstCamera = new int[] {sensorOrientation, front ? 1 : 0,
                getRelativeImageOrientation(getDisplayRotation(), sensorOrientation, front,
                        false)};
    }

    /** The most burst pictures whose exposure is kept until written: more than are in flight. */
    private static final int MAX_EXPOSURES = 64;

    /**
     * How long a written burst picture waits for what its motion needs: the capture result that
     * says how it was exposed, which can come back after the picture itself, and the readings to
     * the end of that exposure, which come in a little after they were read.
     */
    @VisibleForTesting
    static final long MOTION_WAIT_MILLIS = 1_000;

    /**
     * An exposure the old camera API's pictures take from their own Exif once written, as that
     * API says nothing of it as the picture is taken.
     */
    private static final long EXPOSURE_FROM_FILE = -1;

    /** How a burst picture was exposed, and through which camera, until its motion is read. */
    private static final class PictureExposure {
        /** When its first row's exposure started, on the elapsed-realtime clock, in ns. */
        final long startNs;

        /**
         * How long each row was exposed, in nanoseconds, or {@link #EXPOSURE_FROM_FILE} where
         * the picture's Exif says.
         */
        final long exposureNs;

        /** How long the rolling shutter took from the first row to the last, in ns, or 0. */
        final long skewNs;

        /** The camera's sensor orientation, as Camera2 gives it. */
        final int sensorOrientation;

        /** Whether the camera faces the same way as the screen. */
        final boolean front;

        /**
         * How far the sensor's picture turned clockwise to stand upright, unmirrored, as it was
         * exposed.
         */
        final int uprightTurn;

        PictureExposure(long startNs, long exposureNs, long skewNs, int sensorOrientation,
                boolean front, int uprightTurn) {
            this.startNs = startNs;
            this.exposureNs = exposureNs;
            this.skewNs = skewNs;
            this.sensorOrientation = sensorOrientation;
            this.front = front;
            this.uprightTurn = uprightTurn;
        }
    }

    /**
     * Keeps the last few seconds of motion while a burst runs, or null before the first burst.
     * Touched on the main thread only.
     */
    @Nullable
    private MotionHistory mMotionHistory;

    /**
     * How each burst picture was exposed, by its file, until its motion is read. Guarded by
     * itself.
     */
    private final Map<File, PictureExposure> mExposures = new LinkedHashMap<>();

    /** The motion history, made the first time a burst asks for it. */
    @MainThread
    @NonNull
    MotionHistory motionHistory() {
        if (mMotionHistory == null) {
            mMotionHistory = new MotionHistory(getContext());
        }
        return mMotionHistory;
    }

    /**
     * Notes how a burst picture was exposed, as the camera says once it has captured it: when
     * the first row's exposure started, on the camera's clock, how long each row was exposed,
     * and how long the rolling shutter took from the first row to the last, or 0 where the
     * camera does not say.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onPictureExposed(@NonNull File file, long timestampNs, long exposureNs,
            long skewNs) {
        noteExposure(file, MotionRecorder.toElapsedRealtime(timestampNs, System.nanoTime(),
                elapsedRealtimeNanos()), exposureNs, skewNs);
    }

    /**
     * Notes that a burst picture is being exposed now, for a backend that hears of nothing more
     * than its shutter, as the old camera API does: the shutter stands in for the start of the
     * exposure, the picture's Exif says how long it was once written, and the rolling shutter is
     * not known. Coarser than {@link #onPictureExposed}, by the shutter callback's own delay.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onPictureShutter(@NonNull File file) {
        noteExposure(file, elapsedRealtimeNanos(), EXPOSURE_FROM_FILE, 0);
    }

    /** Keeps how a burst picture was exposed, and through which camera, until it is written. */
    @AnyThread
    private void noteExposure(@NonNull File file, long startNs, long exposureNs, long skewNs) {
        int[] camera = mBurstCamera;
        if (camera == null) {
            return;
        }
        PictureExposure exposure = new PictureExposure(startNs, exposureNs, skewNs, camera[0],
                camera[1] != 0, camera[2]);
        synchronized (mExposures) {
            mExposures.remove(file);
            mExposures.put(file, exposure);
            Iterator<File> eldest = mExposures.keySet().iterator();
            while (mExposures.size() > MAX_EXPOSURES) {
                eldest.next();
                eldest.remove();
            }
            // A picture written before its exposure was known waits for it.
            mExposures.notifyAll();
        }
    }

    /**
     * What writes the camera's motion over a burst picture's exposure into its file, or null
     * where nothing has been read, so there is nothing to write. Neither the picture's exposure
     * nor the readings to its end need be in yet: the writer waits up to
     * {@link #MOTION_WAIT_MILLIS} for them.
     */
    @MainThread
    @Nullable
    Runnable pictureMotionWriter(@NonNull File file) {
        MotionHistory history = mMotionHistory;
        return history != null && history.canRead()
                ? () -> writePictureMotion(file, MOTION_WAIT_MILLIS) : null;
    }

    /**
     * Waits until a burst picture's exposure has been noted, or the deadline, on
     * {@link System#nanoTime()}'s clock, has passed.
     *
     * @return whether it was noted
     */
    @WorkerThread
    private boolean awaitExposure(@NonNull File file, long deadlineNanos) {
        synchronized (mExposures) {
            while (!mExposures.containsKey(file)) {
                long left = deadlineNanos - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(mExposures, left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Writes the camera's motion over a burst picture's exposure into its file, where the
     * exposure and the readings over it are known, with a failure logged: the picture is still
     * whole without it.
     */
    @WorkerThread
    void writePictureMotion(@NonNull File file) {
        writePictureMotion(file, 0);
    }

    /**
     * {@link #writePictureMotion(File)}, waiting up to the given time for the picture's exposure
     * to be noted and for the readings to its end to come in.
     */
    @WorkerThread
    private void writePictureMotion(@NonNull File file, long waitMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        awaitExposure(file, deadline);
        try {
            MediaTags tags = MediaTags.open(file);
            MediaTags.CaptureSettings settings = tags.getCaptureSettings();
            double seconds = settings == null ? Double.NaN : settings.getExposureTime();
            long fileExposureNs = seconds > 0 ? Math.round(seconds * 1e9) : 0;
            PictureExposure exposure;
            synchronized (mExposures) {
                exposure = mExposures.get(file);
            }
            MotionHistory history = mMotionHistory;
            if (exposure != null && history != null) {
                history.awaitReadingSince(motionEndNs(exposure, fileExposureNs), deadline);
            }
            List<MediaTags.MotionSample> samples = pictureMotion(file, tags.getRotation(),
                    fileExposureNs);
            if (samples == null) {
                return;
            }
            if (tags.setPictureMotion(samples)) {
                tags.save();
            } else {
                Log.w(TAG, "The " + samples.size() + " motion samples do not fit in " + file);
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to write the camera's motion into " + file, e);
        }
    }

    /**
     * The camera's motion over a burst picture's exposure, in the axes of the picture as its
     * file stores it, or null when its exposure or the readings are not known.
     *
     * @param fileTurn how far the file says to turn its picture clockwise to show it
     * @param fileExposureNs how long the file's Exif says the picture was exposed, in ns, or 0;
     *     taken where the camera did not say
     */
    @AnyThread
    @Nullable
    List<MediaTags.MotionSample> pictureMotion(@NonNull File file, int fileTurn,
            long fileExposureNs) {
        PictureExposure exposure;
        synchronized (mExposures) {
            exposure = mExposures.remove(file);
        }
        MotionHistory history = mMotionHistory;
        if (exposure == null || history == null) {
            return null;
        }
        long exposureNs = exposureNs(exposure, fileExposureNs);
        // As far as the nearest reading either side is looked for, which FrameMotion narrows.
        long fromNs = exposure.startNs - FrameMotion.BRACKET_NS;
        long toNs = exposure.startNs + exposureNs + exposure.skewNs + FrameMotion.BRACKET_NS;
        List<MotionHistory.Reading> readings = history.between(fromNs, toNs);
        if (readings.isEmpty()) {
            return null;
        }
        // Captures are mirrored as the preview is, which for a front camera is mirrored.
        int pictureTurn = MotionRecorder.pictureTurn(exposure.uprightTurn, fileTurn,
                exposure.front);
        return FrameMotion.over(readings, exposure.startNs, exposureNs, exposure.skewNs,
                MotionRecorder.axes(exposure.sensorOrientation, exposure.front), pictureTurn);
    }

    /** How long each row of a burst picture was exposed, in nanoseconds. */
    private static long exposureNs(@NonNull PictureExposure exposure, long fileExposureNs) {
        return exposure.exposureNs == EXPOSURE_FROM_FILE
                ? Math.max(0, fileExposureNs) : exposure.exposureNs;
    }

    /**
     * The last moment a burst picture keeps the readings to, on the elapsed-realtime clock: the
     * end of its last row's exposure, and a margin.
     */
    private static long motionEndNs(@NonNull PictureExposure exposure, long fileExposureNs) {
        return exposure.startNs + exposureNs(exposure, fileExposureNs) + exposure.skewNs
                + FrameMotion.MARGIN_NS;
    }

    /** Now, on the elapsed-realtime clock, in nanoseconds. */
    private static long elapsedRealtimeNanos() {
        return Build.VERSION.SDK_INT >= 17 ? SystemClock.elapsedRealtimeNanos()
                : SystemClock.elapsedRealtime() * 1_000_000L;
    }

    /**
     * How many pictures a second the camera says a burst can take, or 0 when it does not say.
     * Asked as a burst starts.
     */
    @MainThread
    protected float getReportedBurstRate() {
        return 0f;
    }

    /**
     * Whether the platform clicks for every picture of the running burst itself, as the old
     * camera API does where the click cannot be silenced. Asked as its first picture is exposed.
     */
    @MainThread
    protected boolean platformClicksBurstPictures() {
        return false;
    }

    /**
     * Called just before the recorder starts. The tone plays first so that as little of it as
     * possible ends up in the recording.
     */
    public void onRecordingStarting() {
        if (!playsSystemSounds()) {
            mSounds.play(getContext(), MediaActionSound.START_VIDEO_RECORDING,
                    mShutterSoundEnabled);
        }
    }

    /**
     * Called each second a delayed capture counts down: a tick, where the caller wants the
     * camera's sounds. A tick is never required, so it is silent otherwise.
     */
    public void onCountdownTick() {
        mSounds.playTick(getContext(), mShutterSoundEnabled);
    }

    /** Called once the recorder has stopped, so the tone is not in the recording. */
    public void onRecordingStopped() {
        if (!playsSystemSounds()) {
            mSounds.play(getContext(), MediaActionSound.STOP_VIDEO_RECORDING,
                    mShutterSoundEnabled);
        }
    }

    /** Whether the platform plays this backend's camera sounds, as it does for the old API. */
    protected boolean playsSystemSounds() {
        return false;
    }

    /**
     * Whether the library plays the shutter click. A backend whose platform plays its own may
     * still hand the click over, to play the app's sound in its place.
     */
    protected boolean playsOwnClick() {
        return !playsSystemSounds();
    }

    /** Sets a sound of the app's own for the shutter, or 0 for the platform's click. */
    public void setShutterSound(@RawRes int soundRes) {
        mSounds.setShutterSound(soundRes);
    }

    @RawRes
    public int getShutterSound() {
        return mSounds.getShutterSound();
    }

    public void setShutterSoundEnabled(boolean enabled) {
        mShutterSoundEnabled = enabled;
    }

    public boolean isShutterSoundEnabled() {
        return mShutterSoundEnabled;
    }

    /** Loads the sounds as the camera opens, so the first picture's click is not late. */
    void loadSounds() {
        if (playsOwnClick() && (mShutterSoundEnabled || CameraSounds.isRequired())) {
            mSounds.load(getContext());
        }
    }

    void releaseSounds() {
        mSounds.release();
    }

    /**
     * Takes the pictures of a burst as fast as the camera allows, asking the burst where each
     * goes and reporting each to it, until it hands out no more files. A backend that cannot take
     * one right now ends it.
     *
     * <p>Every picture is saved and tagged like one from {@link #takePicture}, but without the
     * flash. Each calls {@link #onBurstShutter} as it is exposed, rather than
     * {@link #onShutter}.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected abstract void startBurst(@NonNull Burst burst);

    /**
     * Records a video. Set a OnVideoCapturedListener to be notified of when
     * the video has finished saving.
     */
    public abstract void startRecording(File file);

    /**
     * Stops recording the video. It's recommended that you set a timeout when recording to avoid
     * excessively large files.
     */
    public abstract void stopRecording();

    /**
     * Returns true if recording.
     */
    public abstract boolean isRecording();

    /**
     * Whether a lens switch during a recording carries it on into the same file. See
     * {@link CameraView#isLensSwitchWhileRecordingSupported}. A backend that says no is never
     * asked to switch during a recording: the view waits for the recording to be reported.
     */
    @MainThread
    public boolean isLensSwitchWhileRecordingSupported() {
        return false;
    }

    /**
     * The size a recording at a quality would be made at on this camera now. See
     * {@link CameraView#getVideoSize}.
     *
     * @return the size, or null where this camera would not record at that quality
     */
    @MainThread
    @RequiresApi(21)
    @Nullable
    public Size getVideoSize(@NonNull CameraView.Quality quality) {
        return null;
    }

    /**
     * Whether a recording on this camera can be paused and resumed into the same file. See
     * {@link CameraView#isRecordingPauseSupported}.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public abstract boolean isRecordingPauseSupported();

    /**
     * Pauses the recording, keeping its file open. Called on the main thread, only while a
     * recording runs unpaused on a camera that supports pausing.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public abstract void pauseRecording();

    /**
     * Carries a paused recording on into the same file. Called on the main thread, only while a
     * recording is paused.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public abstract void resumeRecording();

    /** Whether a recording is running and paused. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public abstract boolean isRecordingPaused();

    /**
     * Informs the CameraView to pause and show the taken video, or that the recording failed if
     * its file was never finished.
     */
    public void showVideoConfirmation(File file) {
        // A recorder can say it stopped cleanly and leave no movie header, as MediaRecorder does
        // on Android 9 when mediaserver dies at a duration limit, and nothing can play that file.
        if (file != null && VideoFormats.isUnfinished(file)) {
            Log.e(TAG, "The recording " + file + " was left unfinished");
            onVideoFailed(CameraErrors.writeFailed("The recording was left unfinished", file,
                    null));
            return;
        }
        attachVideoMetadata(file);
        ProAudioRecorder sound = Build.VERSION.SDK_INT >= 16 ? mOwnSound : null;
        mOwnSound = null;
        if (sound != null && Build.VERSION.SDK_INT >= 16) {
            sound.stop();
        }
        MotionRecorder recorder = mMotion;
        List<MotionRecorder.Reading> motion = recorder == null || file == null
                ? null : recorder.takeReadings();
        List<MotionRecorder.LensShift> shifts = recorder == null || file == null
                ? null : recorder.takeLensShifts();
        boolean hasMotion = (motion != null && !motion.isEmpty())
                || (shifts != null && !shifts.isEmpty());
        long startedMillisOfDay = mRecorderStartedMillisOfDay;
        mRecorderStartedMillisOfDay = -1;
        int timecodeFrameRate = getVideoFrameRate();
        boolean timecode = file != null && isTimecodeEnabled() && startedMillisOfDay >= 0;
        if ((!hasMotion && sound == null) || recorder == null || file == null) {
            if (sound != null && Build.VERSION.SDK_INT >= 16) {
                sound.discard();
            }
            if (timecode) {
                // Written off the thread the recording ended on, and the view hears of the video
                // once its file is finished.
                Runnable confirmation = videoConfirmation(file);
                MOTION_WRITER.execute(() -> {
                    VideoFormats.writeTimecodeQuietly(file, timecodeFrameRate, startedMillisOfDay);
                    onMainThread(confirmation);
                });
                return;
            }
            videoConfirmation(file).run();
            return;
        }
        // The sound recorded apart from the picture and the motion tracks are written off the
        // thread the recording ended on, before the ambient conditions, and the view hears of
        // the video once its file is finished. Where they are timed from is read on the main
        // thread's next turn: frames captured before the stop can still be queued there behind
        // it, and the last of them is the video's last.
        Runnable confirmation = videoConfirmation(file);
        new Handler(Looper.getMainLooper()).post(() -> {
            MotionRecorder.Anchors anchors = recorder.getAnchors(isFrontVideoMirrored());
            MOTION_WRITER.execute(() -> {
                if (sound != null && Build.VERSION.SDK_INT >= 16) {
                    writeSound(sound, file, anchors);
                }
                if (hasMotion) {
                    MotionRecorder.writeQuietly(file, motion == null
                            ? Collections.emptyList() : motion, shifts == null
                            ? Collections.emptyList() : shifts, anchors);
                }
                if (timecode) {
                    VideoFormats.writeTimecodeQuietly(file, timecodeFrameRate,
                            startedMillisOfDay);
                }
                onMainThread(confirmation);
            });
        });
    }

    /** Writes the sound recorded apart from a finished movie into it, at its first frame. */
    @RequiresApi(16)
    @WorkerThread
    private static void writeSound(@NonNull ProAudioRecorder sound, @NonNull File file,
            @NonNull MotionRecorder.Anchors anchors) {
        long firstFrameNs;
        try {
            firstFrameNs = MotionRecorder.firstFrameNs(file, anchors);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to find when " + file + " started; its sound is left out", e);
            sound.discard();
            return;
        }
        sound.writeInto(firstFrameNs);
    }

    /** What the app asks of recordings' sound beyond what the camera does on its own. */
    @NonNull
    ProAudio getProAudio() {
        return mView.getProAudio();
    }

    /**
     * Whether this backend's recorder gives the next recording the sound the app asked for by
     * itself: processed, when {@code processing}, from the chosen input, when {@code input}, and
     * from the chosen direction, when {@code direction}. Where it can't, the recording's sound is
     * recorded apart from its picture. The platform's MediaRecorder processes nothing, takes an
     * input from API 28 and a direction from API 29.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected boolean recordsSoundItself(boolean processing, boolean input, boolean direction) {
        return !processing && (!input || Build.VERSION.SDK_INT >= 28)
                && (!direction || Build.VERSION.SDK_INT >= 29);
    }

    /**
     * Opens the microphone for the recording starting now, apart from the recorder, if the
     * backend's recorder can't give it the sound the app asked for; see
     * {@link #recordsOwnSound()}. Each backend calls it before it sets its recorder up, and
     * then leaves the sound out of that recorder if it returns true.
     *
     * @param file the movie being recorded, which the sound is written into once finished
     * @return whether the sound is being recorded apart from the picture
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @MainThread
    protected final boolean prepareRecordingSound(@NonNull File file) {
        discardOwnSound();
        if (Build.VERSION.SDK_INT < 16 || !recordsSound() || !wantsSoundApart()) {
            return false;
        }
        ProAudio audio = getProAudio();
        File frames;
        try {
            frames = File.createTempFile("sound", ".aac", getContext().getCacheDir());
        } catch (IOException e) {
            Log.w(TAG, "Unable to make room for the recording's sound", e);
            return false;
        }
        ProAudioRecorder sound = new ProAudioRecorder(audio, frames, file,
                getMaxVideoSize(), () -> onMainThread(() -> {
                    if (isRecording()) {
                        mView.stopRecording();
                    }
                }));
        if (!sound.start()) {
            // The recorder records its own sound, as it would have without the options.
            sound.discard();
            return false;
        }
        mOwnSound = sound;
        return true;
    }

    /**
     * Whether a recording started now would have its sound recorded apart from its picture: the
     * app asked for sound the backend's recorder can't give it. A slow-motion or a time-lapse
     * recording has no sound to record.
     */
    @MainThread
    private boolean wantsSoundApart() {
        ProAudio audio = getProAudio();
        boolean processing = audio.needsProcessing();
        boolean input = audio.hasInput();
        boolean direction = audio.hasDirection();
        return (processing || input || direction) && getSlowMotionFrameRate() == 0
                && getTimeLapseSpeed() == 1 && Build.VERSION.SDK_INT >= 16
                && !recordsSoundItself(processing, input, direction);
    }

    /**
     * Whether a recording started now records sound at all, as the view says: one that doesn't
     * leaves the microphone alone and has no sound track. A time-lapse or slow motion records
     * none either way.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final boolean recordsSound() {
        return mView.recordsSound();
    }

    /**
     * Whether the recording under way, or else one started now, has its sound recorded apart
     * from its picture, which has no pause to keep the two in step.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final boolean recordsSoundApart() {
        return isRecording() ? recordsOwnSound() : wantsSoundApart();
    }

    /**
     * Whether the recording under way has its sound recorded apart from its picture, so the
     * backend's recorder records the picture alone.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final boolean recordsOwnSound() {
        return mOwnSound != null;
    }

    /**
     * The processors for a recording whose backend reads the microphone itself, or null when the
     * app asked for nothing a processor does. The backend starts them on the thread that reads
     * the microphone, before the first buffer, and stops them there after the last.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @Nullable
    public final AudioProcessor newSoundProcessor() {
        ProAudio audio = getProAudio();
        return audio.needsProcessing() ? audio.newChain() : null;
    }

    /** The audio input the app chose for recordings, or null for the camera's own choice. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @RequiresApi(23)
    @AnyThread
    @Nullable
    public final AudioDeviceInfo getAudioInput() {
        return getProAudio().getInput();
    }

    /**
     * The way the app chose for the microphone to listen, or
     * {@link CameraView#MICROPHONE_DIRECTION_CAMERA} for the way the camera faces, which is
     * also what this answers below API 29, where no other can be chosen.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @CameraView.MicrophoneDirection
    public final int getMicrophoneDirection() {
        ProAudio audio = getProAudio();
        return audio.hasDirection() ? audio.getDirection()
                : CameraView.MICROPHONE_DIRECTION_CAMERA;
    }

    /** Lets go of sound recorded apart from a recording that didn't finish. */
    @AnyThread
    private void discardOwnSound() {
        ProAudioRecorder sound = mOwnSound;
        mOwnSound = null;
        if (sound != null && Build.VERSION.SDK_INT >= 16) {
            sound.stop();
            sound.discard();
        }
    }

    /**
     * Records the ambient conditions in a finished video and then shows it, as a task for the
     * main thread, made apart from the writer's task that posts it so each runs on the thread it
     * says.
     */
    @NonNull
    private Runnable videoConfirmation(@Nullable File file) {
        return () -> attachAmbientConditions(file, Collections.singletonList(file), null,
                () -> mView.showVideoConfirmation(file));
    }

    /**
     * Called on the main thread once a recording has been reported: its file to its listeners,
     * or its failure, or held for the user to confirm. A backend that held work back so as not
     * to delay the file does it now.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected void onVideoReported() {}

    /**
     * Records the camera's motion with each video, or null before the first one. Volatile, as
     * the camera's threads tell it of frames.
     */
    @Nullable
    private volatile MotionRecorder mMotion;

    /** Where every module writes a finished recording's motion track, one at a time. */
    private static final Executor MOTION_WRITER = Executors.newSingleThreadExecutor();

    /** Runs a task once every recording queued for writing so far is written. */
    @VisibleForTesting
    static void afterWriter(@NonNull Runnable task) {
        MOTION_WRITER.execute(task);
    }

    /**
     * The camera the video starting now is recorded through, which it says in its metadata:
     * whether it faces the same way as the screen, or null before the first video.
     */
    @Nullable
    private volatile Boolean mRecordingFront;

    /**
     * The lens the video starting now is recorded through, or null where the backend cannot
     * say, which leaves its 35 mm equivalent focal length out of the video's metadata.
     */
    @Nullable
    private volatile LensGeometry mRecordingLens;

    /**
     * Notes the camera and lens a video starting now is recorded through, for its metadata,
     * before the backend reconfigures for it.
     */
    void noteRecordingCamera() {
        mRecordingFront = isUsingFrontFacingCamera();
        LensGeometry lens = null;
        try {
            lens = getLensGeometry();
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to read the lens the recording is made through", e);
        }
        mRecordingLens = lens;
    }

    /**
     * The active camera's lens: its focal length, the sensor area it covers and the zoom, as a
     * recording's 35 mm equivalent focal length is worked out from, or null where the backend
     * cannot say.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @Nullable
    protected LensGeometry getLensGeometry() {
        return null;
    }

    /**
     * Starts recording the gyroscope and accelerometer for a video that is starting now, in the
     * axes of the camera recording it.
     */
    void startRecordingMotion() {
        if (mMotion == null) {
            mMotion = new MotionRecorder(getContext());
        }
        mMotion.start(getSensorOrientation(), isUsingFrontFacingCamera(), recordingTimeScale(),
                uprightRecordingTurn());
    }

    /**
     * How far the sensor's picture turns clockwise to stand upright, unmirrored, with the screen
     * as it is now: the turn a recorder that stores the sensor's picture tags its file with. Not
     * the preview's turn, which the old camera API takes the other way round for a front camera,
     * because it mirrors that preview after turning it.
     */
    int uprightRecordingTurn() {
        return getRelativeImageOrientation(getDisplayRotation(), getSensorOrientation(),
                isUsingFrontFacingCamera(), false);
    }

    /**
     * How much longer the next recording shows a moment than it took: a slow-motion recording's
     * capture rate over the rate it plays at, one over a time-lapse's speed, and 1 for any other.
     */
    private double recordingTimeScale() {
        int frameRate = getSlowMotionFrameRate();
        if (frameRate > 0 && Build.VERSION.SDK_INT >= 21) {
            return frameRate / (double) SlowMotion.PLAYBACK_FRAME_RATE;
        }
        return 1d / getTimeLapseSpeed();
    }

    /**
     * Notes that the recorder is asked to start now, for a backend whose recorder starts on its
     * own and says so only afterwards: it can take frames captured before it says it started,
     * so the frames heard of from now on are matched against the movie's too. The backend still
     * calls {@link #onRecorderStarted} once the recorder says it has started.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onRecorderStarting() {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onRecorderStarting();
        }
    }

    /**
     * Notes that the recorder starts taking frames now, so the camera's motion is timed from the
     * first frame it takes. Each backend calls it just before its recorder starts, or, where the
     * recorder starts on its own, as soon as it says it has.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onRecorderStarted() {
        mRecorderStartedMillisOfDay = VideoFormats.millisOfDay(System.currentTimeMillis());
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onRecorderStarted();
        }
        onMainThread(mReportRecordingStarted);
    }

    /**
     * Notes that the recorder is told to stop now, so the camera's motion is timed back from the
     * last frame captured before it. Each backend calls it just before it tells its recorder to
     * stop.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onRecorderStopping() {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onRecorderStopping();
        }
    }

    /**
     * How much of each pause MediaRecorder keeps in its file, in nanoseconds: 30 ms. It moves the
     * frames after a pause back by the pause less that much, so their times cannot meet those
     * before it.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public static final long MEDIA_RECORDER_PAUSE_KEPT_NS = 30_000_000L;

    /**
     * Notes that the recorder paused, so the camera's motion from then until it resumes is left
     * out, as its frames are. Each backend reads the clock just before it tells its recorder to
     * pause, and calls this once the recorder has taken the pause.
     *
     * @param pausedNs when the recorder was told to pause, on the elapsed-realtime clock, as
     *     {@link android.os.SystemClock#elapsedRealtimeNanos} reads it
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onRecorderPaused(long pausedNs) {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onRecorderPaused(pausedNs);
        }
    }

    /**
     * Notes that the recorder resumed, so the camera's motion from then on is moved back as its
     * frames are. Each backend reads the clock just before it tells its recorder to resume, and
     * calls this once the recorder has resumed.
     *
     * @param resumedNs when the recorder was told to resume, on the elapsed-realtime clock, as
     *     {@link android.os.SystemClock#elapsedRealtimeNanos} reads it
     * @param keptNs how much of the pause the recorder keeps in its file, in nanoseconds:
     *     {@link #MEDIA_RECORDER_PAUSE_KEPT_NS} for MediaRecorder, and 0 for a recorder that
     *     leaves out all of it
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onRecorderResumed(long resumedNs, long keptNs) {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onRecorderResumed(resumedNs, keptNs);
        }
    }

    /**
     * Notes that the recorder ended on its own at a duration or size limit, so the stop that
     * follows says nothing about its last frame.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onRecorderStoppedItself() {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onRecorderStoppedItself();
        }
    }

    /**
     * Notes when the camera captured a frame, by its timestamp, as a backend sees each one while
     * recording, up to and past the recorder's stop.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onCameraFrame(long timestampNs) {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onFrame(timestampNs);
        }
    }

    /**
     * Notes how long the sensor took to read a frame out, from its first row to its last, as
     * the camera reports it for each frame while recording.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onFrameReadout(long readoutNs) {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onReadout(readoutNs);
        }
    }

    /**
     * Notes how far optical stabilisation moved the lens's optical centre while the camera
     * captured a frame, as a camera that reports it says with each frame while recording or
     * while a motion stream runs: each shift in pixels of the sensor's active array, along its
     * rows and down its columns, at the moment it was measured, on the camera's clock.
     *
     * @param regionWidth the width of the part of the active array the frame's picture was cut
     *     from, in its pixels
     * @param regionHeight that part's height
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onLensShifts(@NonNull long[] timestampsNs, @NonNull float[] xShifts,
            @NonNull float[] yShifts, float regionWidth, float regionHeight) {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onLensShifts(timestampsNs, xShifts, yShifts, regionWidth, regionHeight);
        }
        MotionStream stream = mMotionStream;
        if (stream != null && Build.VERSION.SDK_INT >= 21) {
            FrameCalibration.Lens lens = getCalibrationLens();
            if (lens != null) {
                stream.onLensShifts(timestampsNs, xShifts, yShifts, lens.focalX(),
                        lens.focalY());
            }
        }
    }

    // ---------- The live motion stream and each frame's lens ----------

    /** The motion stream handing out samples, or null while none runs. */
    @Nullable
    private volatile MotionStream mMotionStream;

    /** How many frames' capture details are kept: more than are ever waiting to be analyzed. */
    private static final int FRAME_DETAILS = 32;

    /**
     * The last frames the camera captured, a ring of {@link #FRAME_DETAILS}
     * {@link CapturedFrame}s. Guarded by itself.
     */
    private final Object[] mFrameDetails = new Object[FRAME_DETAILS];

    /** Where the next frame's details go in {@link #mFrameDetails}. Guarded by it. */
    private int mNextFrameDetails;

    /**
     * How many frames the camera has been heard capturing, which numbers the next. Guarded by
     * {@link #mFrameDetails}.
     */
    private long mFramesCaptured;

    /**
     * The newest frame the camera has said anything of, by timestamp, or the earliest time
     * before it has. Guarded by {@link #mFrameDetails}.
     */
    private long mNewestFrameDetailsNs = Long.MIN_VALUE;

    /**
     * How long a frame's lens calibration waits for what the camera says of the frame: three
     * frames at 30 a second. A camera can hand a frame to analysis before its capture result,
     * which CameraX on a Galaxy Tab S11 Ultra does for every frame.
     */
    private static final long FRAME_DETAILS_WAIT_MS = 100;

    /**
     * How long a frame's lens calibration waits for what the camera says of the frame:
     * {@link #FRAME_DETAILS_WAIT_MS}, unless a test has lengthened it so that a busy machine
     * never decides how the wait ends.
     */
    private volatile long mFrameDetailsWaitMs = FRAME_DETAILS_WAIT_MS;

    /** One frame the camera captured: when, its place among the others, and what it said of it. */
    static final class CapturedFrame {
        /** When the frame's exposure started, on the clock that stamps its image. */
        final long timestampNs;

        /**
         * Its place among every frame the module has heard of, counting from 0, so a gap
         * between two frames' is how many were captured between them.
         */
        final long sequence;

        /**
         * What the camera said of it, a {@link FrameCalibration.Frame}, or null where it says
         * nothing of its frames: an Object, so this loads below API 21.
         */
        @Nullable final Object details;

        CapturedFrame(long timestampNs, long sequence, @Nullable Object details) {
            this.timestampNs = timestampNs;
            this.sequence = sequence;
            this.details = details;
        }

        /** What the camera read as it captured the frame, or null where it said nothing. */
        @RequiresApi(21)
        @Nullable
        CameraReadings readings() {
            if (details == null) {
                return null;
            }
            FrameCalibration.Frame frame = (FrameCalibration.Frame) details;
            return new CameraReadings(frame.iso, frame.exposureNs, frame.focusDiopters, 0);
        }
    }

    /** Notes the motion stream that runs now, or that none does, for the backend to ask for. */
    @MainThread
    void setMotionStream(@Nullable MotionStream stream) {
        MotionStream previous = mMotionStream;
        mMotionStream = stream;
        if ((previous == null) != (stream == null)) {
            onMotionStreamChanged();
        }
    }

    /** Whether a motion stream runs, which asks the camera for its lens's shifts too. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    protected final boolean isMotionStreaming() {
        return mMotionStream != null;
    }

    /**
     * Called as a motion stream starts or stops, for a backend that asks the camera for its
     * lens's shifts only while one runs.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected void onMotionStreamChanged() {}

    /**
     * Notes what the camera said of a frame as it captured it, for that frame's lens calibration
     * once it is analyzed.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @RequiresApi(21)
    public final void onFrameDetails(@NonNull FrameCalibration.Frame frame) {
        onFrameCaptured(frame.timestampNs, frame);
    }

    /**
     * Notes a frame the camera captured at {@code timestampNs}, for a backend whose camera says
     * nothing else of its frames, so analysis can count the frames it never got.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onFrameCaptured(long timestampNs) {
        onFrameCaptured(timestampNs, null);
    }

    /** Notes a frame the camera captured, and what it said of it, if anything. */
    @AnyThread
    private void onFrameCaptured(long timestampNs, @Nullable Object details) {
        synchronized (mFrameDetails) {
            mFrameDetails[mNextFrameDetails] =
                    new CapturedFrame(timestampNs, mFramesCaptured++, details);
            mNextFrameDetails = (mNextFrameDetails + 1) % FRAME_DETAILS;
            mNewestFrameDetailsNs = Math.max(mNewestFrameDetailsNs, timestampNs);
            mFrameDetails.notifyAll();
        }
    }

    /**
     * What the active camera says of its lens, or null where the backend cannot say: the old
     * camera API, whose frames are never analyzed.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @RequiresApi(21)
    @Nullable
    protected FrameCalibration.Lens getCalibrationLens() {
        return null;
    }

    /**
     * The lens calibration of a frame the camera captured, by its timestamp, in the frame's own
     * pixels, or null where the camera said nothing of that frame or its lens. Waits up to
     * {@link #FRAME_DETAILS_WAIT_MS} for what the camera says of a frame newer than any it has
     * said anything of yet.
     */
    @WorkerThread
    @Nullable
    LensCalibration getLensCalibration(long timestampNs, int width, int height) {
        if (Build.VERSION.SDK_INT < 21 || width <= 0 || height <= 0) {
            return null;
        }
        FrameCalibration.Lens lens = getCalibrationLens();
        if (lens == null) {
            return null;
        }
        CapturedFrame captured = getCapturedFrame(timestampNs);
        return captured == null || captured.details == null ? null
                : FrameCalibration.calibrate(lens, (FrameCalibration.Frame) captured.details,
                        width, height);
    }

    /**
     * The frame the camera captured at {@code timestampNs}, or null where it has not been heard
     * of. Waits up to {@link #FRAME_DETAILS_WAIT_MS} for what the camera says of a frame newer
     * than any it has said anything of yet.
     */
    @WorkerThread
    @Nullable
    CapturedFrame getCapturedFrame(long timestampNs) {
        CapturedFrame frame;
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(mFrameDetailsWaitMs);
        synchronized (mFrameDetails) {
            while ((frame = frameDetails(timestampNs)) == null
                    // A camera that says nothing of its frames is not waited for, nor one that
                    // has said something of a later frame and so has passed this one by.
                    && mNewestFrameDetailsNs != Long.MIN_VALUE
                    && mNewestFrameDetailsNs < timestampNs) {
                long leftMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (leftMs <= 0) {
                    break;
                }
                try {
                    mFrameDetails.wait(leftMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return frame;
    }

    /** Sets how long a frame's lens calibration waits for what the camera says of the frame. */
    @VisibleForTesting
    @AnyThread
    void setFrameDetailsWaitForTesting(long millis) {
        mFrameDetailsWaitMs = millis;
    }

    /** The frame the camera captured, by its timestamp, or null. Holds mFrameDetails. */
    @Nullable
    private CapturedFrame frameDetails(long timestampNs) {
        for (Object details : mFrameDetails) {
            if (details != null && ((CapturedFrame) details).timestampNs == timestampNs) {
                return (CapturedFrame) details;
            }
        }
        return null;
    }

    /**
     * Notes when the camera captured a frame the preview has just shown, by its timestamp, for a
     * backend that hears of frames only that way. The preview shows frames late and skips some,
     * so the frames it never showed before the recorder's stop are counted along the frame rate.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public final void onCameraFrameShown(long timestampNs) {
        MotionRecorder motion = mMotion;
        if (motion != null) {
            motion.onShownFrame(timestampNs);
        }
    }

    /** Stops reading the sensors, keeping what they read for the video being finished. */
    void stopRecordingMotion() {
        if (mMotion != null) {
            mMotion.stop();
        }
    }

    /**
     * How far the active camera's sensor turns its picture clockwise to stand it upright on the
     * device in its natural orientation, as Camera2 says it.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected int getSensorOrientation() {
        return 0;
    }

    /**
     * Whether the active camera stamps its frames on the elapsed-realtime clock sensor events
     * are stamped with, rather than the monotonic clock, which stops while the device sleeps.
     * False here: the old camera API's frames come through a SurfaceTexture, which stamps them
     * on the monotonic clock.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    protected boolean isCameraClockRealtime() {
        return false;
    }

    /**
     * Writes which device recorded the video, when, and where if the app may know, which
     * MediaRecorder leaves out, as both user data and keyed metadata. Done before the caller is
     * told, so it is handed a finished file.
     */
    private void attachVideoMetadata(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        long now = System.currentTimeMillis();
        VideoMetadata.Builder metadata = new VideoMetadata.Builder()
                .set(VideoMetadata.Tag.MAKE, Build.MANUFACTURER)
                .set(VideoMetadata.Tag.MODEL, Build.MODEL)
                .set(VideoMetadata.Tag.SOFTWARE, Exif.softwareName(getContext()))
                .set(VideoMetadata.Tag.CREATION_DATE, isoDate(now))
                .set(VideoMetadata.Tag.YEAR, year(now));
        Boolean front = mRecordingFront;
        if (front != null) {
            metadata.set(VideoMetadata.Tag.CAMERA_IDENTIFIER,
                    front ? RecordedMotion.FRONT : RecordedMotion.BACK);
            // Which way round the backend stored the picture: the old API stores a front
            // camera's as the lens saw it, the others mirrored as the preview showed it.
            metadata.setLibraryKey(VideoMetadata.KEY_MIRRORED,
                    front && isFrontVideoMirrored() ? 1 : 0);
        }
        int focalLength35mm = focalLength35mm(file, mRecordingLens);
        if (focalLength35mm > 0) {
            metadata.set(VideoMetadata.Tag.CAMERA_FOCAL_LENGTH_35MM,
                    Integer.toString(focalLength35mm));
        }
        Location location = getLocation();
        if (location != null) {
            metadata.setLocation(location.getLatitude(), location.getLongitude())
                    .set(VideoMetadata.Tag.LOCATION_ROLE, LOCATION_ROLE_SHOOTING);
            if (location.getTime() > 0) {
                metadata.set(VideoMetadata.Tag.LOCATION_DATE, isoDate(location.getTime()));
            }
        }
        VideoMetadata.write(file, metadata);
    }

    /**
     * Rewrites a picture taken as HEIF from the camera's JPEG, and records the conditions a
     * capture was taken in, from the ambient sensors, and the way its lens pointed as it started,
     * in each of its files that can keep them, then hands the capture on, on the main thread.
     *
     * <p>A HEIF is encoded, and a picture gains an XMP segment, which rewrites the file, so the
     * writing is done on a thread of its own rather than the main one, one capture at a time
     * and in the order they arrived. A JPEG on a device with none of the sensors is left as it
     * is and handed on at once, unless one before it is still being written, which it waits
     * behind to keep the order.</p>
     *
     * <p>It runs on the thread the capture is handed over on, which is the main one, and has no
     * thread annotation of its own. A video is handed over from inside the recorder's
     * {@code stopRecording}, which lint takes for a worker thread, so a main-thread annotation
     * here would fail every backend's video path. A picture's hand-off is held to the main
     * thread by the view's own {@code showImageConfirmation}.</p>
     *
     * @param capture the file the capture is reported as, which its attitude is noted under
     * @param heif the picture to rewrite as HEIF, or null
     */
    private void attachAmbientConditions(@Nullable File capture, @NonNull List<File> files,
            @Nullable File heif, @NonNull Runnable then) {
        CameraAttitude.Reading attitude = attitudeOf(capture);
        AmbientConditions conditions = withElevation(getAmbientConditions(),
                attitude == null ? Double.NaN : attitude.elevation);
        float heading = attitude == null ? Float.NaN : attitude.heading;
        boolean magnetic = attitude != null && attitude.magnetic;
        if (conditions == null && Float.isNaN(heading) && heif == null
                && mPendingAmbientWrites.get() == 0) {
            then.run();
            return;
        }
        boolean square = getAspectRatio() == CameraView.AspectRatio.RATIO_1_1
                && !isMotionPhotoEnabled();
        int quality = getPictureQuality();
        mPendingAmbientWrites.incrementAndGet();
        mAmbientWriter.execute(() -> {
            // Only a device that can encode one marks a picture as HEIF.
            if (heif != null && Build.VERSION.SDK_INT >= 28) {
                HeifPictures.rewrite(heif, quality, square);
            }
            writeAmbientConditions(files, conditions, heading, magnetic);
            mAmbientHandOff.post(() -> {
                mPendingAmbientWrites.decrementAndGet();
                then.run();
            });
        });
    }

    /**
     * The ambient conditions with the camera's elevation among them, or null when there is
     * neither.
     */
    @Nullable
    @AnyThread
    static AmbientConditions withElevation(@Nullable AmbientConditions ambient,
            double elevation) {
        if (Double.isNaN(elevation)) {
            return ambient;
        }
        AmbientConditions.Builder builder = new AmbientConditions.Builder()
                .setCameraElevationAngle(elevation);
        if (ambient != null) {
            builder.setTemperature(ambient.getTemperature())
                    .setHumidity(ambient.getHumidity())
                    .setPressure(ambient.getPressure())
                    .setWaterDepth(ambient.getWaterDepth())
                    .setAcceleration(ambient.getAcceleration())
                    .setIlluminance(ambient.getIlluminance());
        }
        return builder.build();
    }

    /**
     * Writes the conditions and the heading into each file that can keep them, logging those
     * that cannot.
     *
     * @param heading which way the lens faced, in degrees clockwise from north, or NaN
     * @param magnetic whether the heading is from magnetic north rather than true north
     */
    @WorkerThread
    private static void writeAmbientConditions(@NonNull List<File> files,
            @Nullable AmbientConditions conditions, float heading, boolean magnetic) {
        if (conditions == null && Float.isNaN(heading)) {
            return;
        }
        for (File file : files) {
            if (file == null || !file.exists()) {
                continue;
            }
            try {
                MediaTags tags = MediaTags.open(file);
                boolean changed = conditions != null && tags.setAmbientConditions(conditions);
                changed |= !Float.isNaN(heading) && tags.setHeading(heading, magnetic);
                if (changed) {
                    tags.save();
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Unable to record the conditions in " + file, e);
            }
        }
    }

    /**
     * A recorded video's 35 mm equivalent focal length, from the lens it was recorded through
     * and the shape of its frame, or 0 where either is not known.
     */
    private static int focalLength35mm(@NonNull File file, @Nullable LensGeometry lens) {
        if (lens == null) {
            return 0;
        }
        int[] size = VideoMetadata.videoSize(file);
        return size == null ? 0 : lens.focalLength35mm(size[0], size[1]);
    }

    /** ISO 8601, which is what a reader expects to find in the creation-date box. */
    private static String isoDate(long timestamp) {
        SimpleDateFormat format =
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
        return format.format(new Date(timestamp));
    }

    /** The year, in the timezone the recording was made in. */
    private static String year(long timestamp) {
        return new SimpleDateFormat("yyyy", Locale.US).format(new Date(timestamp));
    }

    /**
     * Reports a recording that failed, for no reason the backend could name.
     *
     * @deprecated Say why, with {@link #onVideoFailed(CameraError)}.
     */
    @Deprecated
    public void onVideoFailed() {
        onVideoFailed(new CameraError.Unknown("The recording failed"));
    }

    /** Reports a recording that failed, and why. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void onVideoFailed(@NonNull CameraError error) {
        if (mMotion != null) {
            mMotion.discard();
        }
        discardOwnSound();
        mView.onVideoFailed(error);
    }

    /**
     * The error for a recorder that could not be prepared or started: the missing microphone
     * permission, if it is missing, since a recorder asked for sound refuses without it; then the
     * volume, if it is full; then the cause.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public CameraError recordingError(@NonNull String message, @Nullable File file,
            @Nullable Throwable cause) {
        if (recordsSound() && !PermissionChecker.hasPermissions(
                getContext(), Manifest.permission.RECORD_AUDIO)) {
            return new CameraError.PermissionDenied(Manifest.permission.RECORD_AUDIO, cause);
        }
        return CameraErrors.writeFailed(message, file, cause);
    }

    protected void onCameraError(Throwable error) {
        mView.onCameraError(error);
    }

    public abstract void setLensFacing(CameraView.LensFacing lensFacing);

    public abstract void toggleCamera();

    public abstract boolean hasFrontFacingCamera();

    /**
     * Whether a second view on the other lens can open beside this one, with both previewing and
     * each able to record or stream at the same time. False here: the old camera API streams one
     * camera at a time.
     */
    @MainThread
    public boolean canStreamWith(@NonNull CameraView.LensFacing other) {
        return false;
    }

    /**
     * Whether a second view on the other lens can preview beside this one while this one
     * records, which is all a recording inset asks of the other camera. Where both can record,
     * one can; a backend that can preview two cameras but record only one says so here.
     */
    @MainThread
    public boolean canPreviewBesideRecording(@NonNull CameraView.LensFacing other) {
        return canStreamWith(other);
    }

    public abstract boolean isUsingFrontFacingCamera();

    /**
     * Which way the camera in use faces. A backend that can open a camera plugged into the device
     * overrides this to report {@link CameraView.LensFacing#EXTERNAL} for one.
     */
    @NonNull
    public CameraView.LensFacing getLensFacing() {
        return isUsingFrontFacingCamera() ? CameraView.LensFacing.FRONT : CameraView.LensFacing.BACK;
    }

    /**
     * Whether the device has a camera facing that way now. A backend that can open a camera
     * plugged into the device overrides this; otherwise there is never an external one.
     */
    public boolean hasCamera(@NonNull CameraView.LensFacing lensFacing) {
        switch (lensFacing) {
            case FRONT:
                return hasFrontFacingCamera();
            case BACK:
                return true;
            case EXTERNAL:
            default:
                return false;
        }
    }

    public abstract void focus(Rect focus, Rect metering);

    /**
     * Zooms to a ratio in the camera's own terms, where 1 is the main lens, held to
     * {@link #getMinZoomRatio} and {@link #getMaxZoomRatio}. A backend calls
     * {@link #onZoomChanged} whenever the ratio it answers {@link #getZoomRatio} with changes.
     */
    public abstract void setZoomRatio(float zoomRatio);

    public abstract float getZoomRatio();

    /** Below 1 on a camera that can switch to an ultra-wide lens, and otherwise 1. */
    public abstract float getMinZoomRatio();

    /** 1 on a camera that cannot zoom. */
    public abstract float getMaxZoomRatio();

    /**
     * The exact ratios worth a button, in increasing order. See {@link ZoomMath#presets}.
     * CameraView labels them.
     */
    @NonNull
    public abstract float[] getZoomPresets();

    /**
     * The physical lenses behind the open camera, widest first, or none where there is no choice:
     * a camera with one lens, or a backend that cannot pick one.
     */
    @NonNull
    public List<CameraLens> getLenses() {
        return Collections.emptyList();
    }

    /**
     * Picks the lens every stream comes from, or null for the camera to switch lenses as it zooms.
     * A lens of another camera is kept, and applies once that camera is open again. Backends that
     * apply it override this to reconfigure.
     */
    public synchronized void setLens(@Nullable CameraLens lens) {
        mLens = lens;
    }

    /** The lens picked, whether or not it is the open camera's, or null. */
    @Nullable
    public synchronized CameraLens getLens() {
        return mLens;
    }

    /** The lens picked, where it is one of the open camera's, which is when it applies. */
    @Nullable
    protected final CameraLens activeLens() {
        CameraLens lens = getLens();
        return lens != null && getLenses().contains(lens) ? lens : null;
    }

    /**
     * Zooms to a position in the camera's range, from 0 to {@link #getMaxZoomLevel}.
     *
     * <p>Worked out from the ratio here rather than by each backend, so that a level is the same
     * zoom on all of them.</p>
     */
    public final void setZoomLevel(int zoomLevel) {
        setZoomRatio(ZoomMath.ratioForLevel(zoomLevel, getMinZoomRatio(), getMaxZoomRatio()));
    }

    public final int getZoomLevel() {
        return ZoomMath.levelForRatio(getZoomRatio(), getMinZoomRatio(), getMaxZoomRatio());
    }

    public final int getMaxZoomLevel() {
        return ZoomMath.MAX_ZOOM_LEVEL;
    }

    public final boolean isZoomSupported() {
        return getMaxZoomRatio() > getMinZoomRatio();
    }

    /** Tells the view the zoom is now at this ratio. */
    protected final void onZoomChanged(float zoomRatio) {
        onMainThread(() -> getView().onZoomChanged(zoomRatio));
    }

    protected abstract int getRelativeCameraOrientation();

    /**
     * Degrees the camera's own coordinates, which focus and metering areas are in, are turned
     * from the view, so that a tap lands under the finger and an area is shown where the camera
     * looks. The relative orientation, for a backend that reports it without taking off a front
     * camera's mirroring.
     */
    protected int getAreaOrientation() {
        return getRelativeCameraOrientation();
    }

    /**
     * Whether the preview shows the camera's frame mirrored after turning it by
     * {@link #getAreaOrientation}, so that a tap is unmirrored before it is turned into the
     * camera's coordinates, which never are. Every backend mirrors a user-facing lens's preview.
     */
    protected boolean isAreaMirrored() {
        return isUsingFrontFacingCamera();
    }

    /**
     * The frame focus and metering areas span, in the camera's own orientation and coordinates,
     * which the preview shows turned and center-cropped to fill the view. A tap is placed on the
     * part of it the view shows. Null for a backend whose areas already span what the view shows.
     */
    @Nullable
    protected RectF getAreaFrame() {
        return null;
    }

    public void setQuality(CameraView.Quality quality) {
        mQuality = quality;
    }

    /** The JPEG quality every backend is asked for unless the app says otherwise. */
    public static final int DEFAULT_PICTURE_QUALITY = 95;

    /** The quality of a JPEG that is to be encoded as HEIF: the highest. */
    private static final int HEIF_SOURCE_QUALITY = 100;

    /**
     * How hard a still capture is compressed, from 1 to 100.
     *
     * <p>Left alone, every backend takes whatever the device chose, which is not the same number
     * on any two phones and on some is low enough to show. 95 is where a JPEG stops being
     * visibly different from the uncompressed frame while still being a fraction of the size of
     * one encoded at 100, and it is what the manufacturers' own apps settle around.</p>
     */
    public void setPictureQuality(int percent) {
        mPictureQuality = Math.max(1, Math.min(percent, 100));
    }

    public int getPictureQuality() {
        return mPictureQuality;
    }

    public CameraView.Quality getQuality() {
        return mQuality;
    }

    public void setMaxVideoDuration(long duration) {
        mMaxVideoDuration = duration;
    }

    public long getMaxVideoDuration() {
        return mMaxVideoDuration;
    }

    public void setMaxVideoSize(long size) {
        mMaxVideoSize = size;
    }

    public long getMaxVideoSize() {
        return mMaxVideoSize;
    }

    public void setFlash(CameraView.Flash flash) {
        mFlash = flash;
    }

    public CameraView.Flash getFlash() {
        return mFlash;
    }

    public synchronized void setDynamicRange(CameraView.DynamicRange dynamicRange) {
        if (dynamicRange == null) throw new NullPointerException("dynamicRange cannot be null");
        mDynamicRange = dynamicRange;
    }

    public synchronized CameraView.DynamicRange getDynamicRange() {
        return mDynamicRange;
    }

    public synchronized boolean isDynamicRangeSupported(CameraView.DynamicRange dynamicRange) {
        return dynamicRange == CameraView.DynamicRange.SDR;
    }

    /**
     * Whether the camera now open can show its preview in HDR on this display. A camera that
     * streams no HDR frames, or a display that shows none, cannot.
     */
    @MainThread
    public boolean isHdrPreviewSupported() {
        return false;
    }

    /**
     * @deprecated Use {@link #setPhotoMode}. This asks for the extension's mode, run only
     *     through the camera's own processing.
     */
    @Deprecated
    public void setExtension(CameraView.Extension extension) {
        if (extension == null) throw new NullPointerException("extension cannot be null");
        setPhotoMode(extension.photoMode, true /* ownOnly */);
    }

    /**
     * @deprecated Use {@link #getPhotoMode}. This returns the extension named for it.
     */
    @Deprecated
    public CameraView.Extension getExtension() {
        return CameraView.Extension.fromPhotoMode(getPhotoMode());
    }

    /**
     * @deprecated Use {@link #isPhotoModeSupported}. This says whether the camera runs the
     *     extension's mode through its own processing.
     */
    @Deprecated
    public boolean isExtensionSupported(CameraView.Extension extension) {
        return extension != null && (extension == CameraView.Extension.NONE
                || usesOwnPhotoMode(extension.photoMode));
    }

    /**
     * Asks for a photo mode. See {@link CameraView#setPhotoMode}, which refuses one while
     * something it cannot run beside is going; this keeps whatever it is given.
     *
     * @throws IllegalArgumentException for a number that is not a {@link CameraView.PhotoMode}
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public void setPhotoMode(@CameraView.PhotoMode int photoMode) {
        setPhotoMode(photoMode, false /* ownOnly */);
    }

    /**
     * Keeps the mode, and reconfigures the camera for it on the main thread, from any thread.
     *
     * @param ownOnly whether the mode runs only through the camera's own processing, as one
     *     asked for through the deprecated extension calls does
     */
    private void setPhotoMode(@CameraView.PhotoMode int photoMode, boolean ownOnly) {
        CameraView.checkPhotoMode(photoMode);
        // With no mode, how it was asked for changes nothing, so it is not kept either.
        ownOnly &= photoMode != CameraView.PhotoMode.NONE;
        synchronized (this) {
            if (mPhotoMode == photoMode && mPhotoModeOwnOnly == ownOnly) {
                return;
            }
            mPhotoMode = photoMode;
            mPhotoModeOwnOnly = ownOnly;
        }
        onMainThread(mApplyPhotoMode);
    }

    /**
     * Whether the photo mode was asked for through the deprecated extension calls, which run it
     * only through the camera's own processing.
     */
    @AnyThread
    final synchronized boolean isPhotoModeOwnOnly() {
        return mPhotoModeOwnOnly;
    }

    /** The photo mode asked for, which the active camera may not have. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @CameraView.PhotoMode
    public synchronized int getPhotoMode() {
        return mPhotoMode;
    }

    /**
     * Whether the active camera can take pictures in a photo mode: through its own processing,
     * or through the library's where it has none. NONE always.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public boolean isPhotoModeSupported(@CameraView.PhotoMode int photoMode) {
        if (photoMode == CameraView.PhotoMode.NONE) {
            return true;
        }
        // The library's first: the camera's own can mean asking the extension service.
        return canProcessPhotoMode(photoMode) || usesOwnPhotoMode(photoMode);
    }

    /**
     * Asks which photo modes the active camera can take, as {@link #isPhotoModeSupported} says,
     * and hands them to {@code answer} on the main thread, starting with NONE. The camera's own
     * modes are asked for off the main thread, so a slow extension service holds up only the
     * answer.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void askSupportedPhotoModes(@NonNull Consumer<int[]> answer) {
        Callable<Set<Integer>> askOwn = askOwnPhotoModes();
        PHOTO_MODE_QUESTIONS.execute(() -> {
            Set<Integer> own;
            try {
                own = askOwn.call();
            } catch (Exception error) {
                Log.w(TAG, "The camera could not list its own photo modes", error);
                own = Collections.emptySet();
            }
            List<Integer> supported = new ArrayList<>();
            supported.add(CameraView.PhotoMode.NONE);
            for (int photoMode = CameraView.PhotoMode.NONE + 1;
                    photoMode <= CameraView.PhotoMode.AUTO; photoMode++) {
                boolean ownUsed = own.contains(photoMode)
                        && !(photoMode == CameraView.PhotoMode.BACKGROUND_BLUR
                                && sBlurFallbackForced);
                if (canProcessPhotoMode(photoMode) || ownUsed) {
                    supported.add(photoMode);
                }
            }
            int[] modes = new int[supported.size()];
            for (int i = 0; i < modes.length; i++) {
                modes[i] = supported.get(i);
            }
            onMainThread(() -> answer.accept(modes));
        });
    }

    /**
     * What to call, off the main thread, for the photo modes the active camera runs itself, as
     * {@link #offersOwnPhotoMode} says. This one reads them here, which suits a backend that
     * answers from what it already knows; one that asks a service for them overrides it.
     */
    @MainThread
    @NonNull
    protected Callable<Set<Integer>> askOwnPhotoModes() {
        Set<Integer> own = new HashSet<>();
        for (int photoMode = CameraView.PhotoMode.NONE + 1;
                photoMode <= CameraView.PhotoMode.AUTO; photoMode++) {
            if (offersOwnPhotoMode(photoMode)) {
                own.add(photoMode);
            }
        }
        return () -> own;
    }

    /**
     * Whether a photo mode the active camera supports is asked for, while which the camera takes
     * pictures and nothing else. See {@link CameraView#setPhotoMode}.
     *
     * <p>Not while the library's HDR gives way to Ultra HDR: an Ultra HDR picture keeps the
     * scene's whole range of light already, which is what the library's HDR evens out into an
     * ordinary JPEG, so with Ultra HDR asked for and written, the pictures are Ultra HDR.</p>
     */
    @AnyThread
    protected final boolean isPhotoModeOn() {
        int photoMode;
        boolean ownOnly;
        synchronized (this) {
            photoMode = mPhotoMode;
            ownOnly = mPhotoModeOwnOnly;
        }
        if (photoMode == CameraView.PhotoMode.NONE) {
            return false;
        }
        if (usesOwnPhotoMode(photoMode)) {
            return true;
        }
        return !ownOnly && canProcessPhotoMode(photoMode) && !yieldsToUltraHdr(photoMode);
    }

    /**
     * The mode the library processes pictures in itself, after taking them, or NONE: with no
     * mode on, one the camera runs itself, and background blur drawn live through the frames.
     * Background blur where the frames could be drawn but are not, as when the segmenter would
     * not start on them, is done to each picture instead.
     */
    @AnyThread
    @CameraView.PhotoMode
    final int getProcessedPhotoMode() {
        if (!isPhotoModeOn()) {
            return CameraView.PhotoMode.NONE;
        }
        int photoMode = getPhotoMode();
        if (usesOwnPhotoMode(photoMode)) {
            return CameraView.PhotoMode.NONE;
        }
        if (photoMode == CameraView.PhotoMode.BACKGROUND_BLUR
                && (mBlurFallback != null || !canBlurPictures())) {
            // Drawn live, which blurs the picture as it is drawn; or not to be had at all.
            return CameraView.PhotoMode.NONE;
        }
        return photoMode;
    }

    /**
     * Whether the library can take pictures in a photo mode itself, on any camera: night, HDR and
     * auto by merging a burst, face retouch with the platform's face detector, and background
     * blur through ML Kit's segmenter, drawn live where the frames can be and on each picture
     * where they cannot.
     */
    @AnyThread
    private boolean canProcessPhotoMode(@CameraView.PhotoMode int photoMode) {
        switch (photoMode) {
            case CameraView.PhotoMode.BACKGROUND_BLUR:
                return canBlurBackground() || canBlurPictures();
            case CameraView.PhotoMode.HDR:
            case CameraView.PhotoMode.NIGHT:
            case CameraView.PhotoMode.FACE_RETOUCH:
            case CameraView.PhotoMode.AUTO:
                return true;
            case CameraView.PhotoMode.NONE:
            default:
                return false;
        }
    }

    /** Whether the library can blur the background of a picture after taking it. */
    @AnyThread
    private static boolean canBlurPictures() {
        return Build.VERSION.SDK_INT >= 21 && SegmentationAnalyzer.isAvailable();
    }

    /**
     * Whether the library's HDR gives way to Ultra HDR, which is asked for and written by the
     * active camera. See {@link #isPhotoModeOn}.
     */
    @AnyThread
    private boolean yieldsToUltraHdr(@CameraView.PhotoMode int photoMode) {
        return photoMode == CameraView.PhotoMode.HDR
                && getPictureFormat() == CameraView.PictureFormat.ULTRA_HDR
                && writesPictureFormat(CameraView.PictureFormat.ULTRA_HDR);
    }

    /**
     * The mode the camera's own processing is to run, or NONE: with no mode asked for, on a
     * camera without the one asked for, and while the library blurs the background in its place.
     */
    @AnyThread
    @CameraView.PhotoMode
    protected final int getOwnPhotoMode() {
        int photoMode = getPhotoMode();
        return photoMode != CameraView.PhotoMode.NONE && usesOwnPhotoMode(photoMode)
                ? photoMode : CameraView.PhotoMode.NONE;
    }

    /**
     * The mode a picture is taken in, for its Exif: the one asked for while it is on, and
     * otherwise NONE.
     */
    @AnyThread
    @CameraView.PhotoMode
    protected final int getPhotoModeInUse() {
        return isPhotoModeOn() ? getPhotoMode() : CameraView.PhotoMode.NONE;
    }

    /**
     * Whether the active camera runs a photo mode through its own processing. A backend whose
     * camera can override this; NONE never reaches it.
     */
    @AnyThread
    protected boolean offersOwnPhotoMode(@CameraView.PhotoMode int photoMode) {
        return false;
    }

    /** {@link #offersOwnPhotoMode}, unless a test has the library blur in the camera's place. */
    @AnyThread
    private boolean usesOwnPhotoMode(@CameraView.PhotoMode int photoMode) {
        if (photoMode == CameraView.PhotoMode.BACKGROUND_BLUR && sBlurFallbackForced) {
            return false;
        }
        return offersOwnPhotoMode(photoMode);
    }

    /** Has the library's photo mode processing done by a test's, or by its own again for null. */
    @VisibleForTesting
    static void setPhotoModeProcessorForTesting(@Nullable PhotoModeProcessor processor) {
        sPhotoModeProcessorForTesting = processor;
    }

    /** Waits for the photo mode processing already asked for, for a test. */
    @VisibleForTesting
    static void awaitPhotoModeProcessing() throws Exception {
        PHOTO_MODE_EXECUTOR.submit(() -> {}).get(30, TimeUnit.SECONDS);
    }

    /** The library's photo mode processing, or a test's in its place. */
    @NonNull
    private PhotoModeProcessor photoModeProcessor() {
        PhotoModeProcessor forTesting = sPhotoModeProcessorForTesting;
        return forTesting != null ? forTesting : mPhotoModeProcessor;
    }

    /**
     * Whether the library can blur the background itself: it segments each frame and draws the
     * blur through GL, so it needs frames to read, frames it can draw, and ML Kit's segmenter.
     */
    @AnyThread
    private boolean canBlurBackground() {
        return Build.VERSION.SDK_INT >= 21 && isFrameEffectSupported()
                && isFrameAnalysisSupported() && SegmentationAnalyzer.isAvailable();
    }

    /**
     * Has background blur go through the segmenter on every camera, the ones with a blur of their
     * own included.
     */
    @VisibleForTesting
    static void setBlurFallbackForced(boolean forced) {
        sBlurFallbackForced = forced;
    }

    /**
     * Called on the main thread once the photo mode asked for has changed, for a backend to
     * reconfigure the camera around it.
     */
    @MainThread
    protected void onPhotoModeChanged() {}

    /**
     * Starts the library's background blur, or stops it, to match the mode asked for and the
     * active camera. Called as the mode changes, as the camera opens, and whenever a session is
     * configured: a camera can turn out to have a blur of its own once it is up, and a lens
     * switch trades one camera for another. The camera permission is checked again, since one
     * revoked since the camera opened leaves nothing to segment.
     */
    @MainThread
    protected final void applyBlurFallback() {
        if (Build.VERSION.SDK_INT < 21) {
            // Below it there is no segmenter to blur with, and no blur running to stop.
            return;
        }
        boolean wanted = isPhotoModeOn()
                && getPhotoMode() == CameraView.PhotoMode.BACKGROUND_BLUR
                && !usesOwnPhotoMode(CameraView.PhotoMode.BACKGROUND_BLUR)
                && canBlurBackground() && getView().isCameraActive();
        if (wanted == (mBlurFallback != null)) {
            return;
        }
        if (!wanted) {
            stopBlurFallback();
            return;
        }
        BackgroundBlur blur = new BackgroundBlur();
        // Drawn in place of the caller's renderer from the first frame the segmenter sees.
        mBlurFallback = blur;
        onFrameDrawingChanged();
        boolean started = false;
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            started = startBlurSegmentation(blur::setMask);
        }
        if (!started) {
            Log.w(TAG, "The background cannot be blurred on this device");
            mBlurFallback = null;
            onFrameDrawingChanged();
        }
    }

    /** Stops the library's background blur, if it is running, and lets the segmenter go. */
    @MainThread
    final void stopBlurFallback() {
        if (mBlurFallback == null) {
            return;
        }
        mBlurFallback = null;
        stopSegmentation();
        onFrameDrawingChanged();
    }

    /** Whether the library is blurring the background itself. */
    @MainThread
    protected final boolean isBlurringBackground() {
        return mBlurFallback != null;
    }

    /**
     * Whether the recording just made from the user-facing lens is written mirrored, as its
     * preview shows it. False where its frames could not be flipped, and the file plays
     * unmirrored.
     */
    public boolean isFrontVideoMirrored() {
        return false;
    }

    /** See {@link CameraView#setTimeLapseSpeed}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized void setTimeLapseSpeed(@IntRange(from = 1) int speed) {
        if (speed < 1) {
            throw new IllegalArgumentException("Time-lapse speed must be at least 1: " + speed);
        }
        mTimeLapseSpeed = speed;
    }

    /** How many times faster than it happened the next recording plays; 1 records normally. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @IntRange(from = 1)
    public synchronized int getTimeLapseSpeed() {
        return mTimeLapseSpeed;
    }

    public synchronized void setStabilizationEnabled(boolean enabled) {
        // Back to the best available.
        mStabilizationMode = null;
        mStabilizationEnabled = enabled;
    }

    public synchronized boolean isStabilizationEnabled() {
        return mStabilizationEnabled;
    }

    /**
     * Picks a stabilization mode: OFF turns stabilization off, any other turns it on in that
     * mode. An open camera without the mode refuses it, as it refuses stabilization turned on.
     * Picked while closed, it is kept, and a lens that lacks it applies the best it has. Backends
     * that apply the mode to a session override this to reconfigure.
     */
    public void setStabilizationMode(@NonNull CameraView.StabilizationMode mode) {
        if (hasActiveCamera() && !getSupportedStabilizationModes().contains(mode)) {
            Log.w(TAG, "Ignoring " + mode + " stabilization, which the active camera lacks");
            return;
        }
        synchronized (this) {
            mStabilizationMode = mode;
            mStabilizationEnabled = mode != CameraView.StabilizationMode.OFF;
        }
    }

    /**
     * Whether a camera is open, whose answers to the supported sets are its own. A setting it
     * lacks is refused then, and kept while closed, for the camera that opens to apply as far as
     * it can.
     */
    protected boolean hasActiveCamera() {
        return false;
    }

    /** The mode picked, or null where stabilization follows its switch to the best available. */
    @Nullable
    protected final synchronized CameraView.StabilizationMode getPickedStabilizationMode() {
        return mStabilizationMode;
    }

    @NonNull
    public CameraView.StabilizationMode getStabilizationMode() {
        CameraView.StabilizationMode picked = getPickedStabilizationMode();
        if (picked != null) {
            return picked;
        }
        return isStabilizationEnabled() ? bestStabilizationMode() : CameraView.StabilizationMode.OFF;
    }

    /** The mode stabilization turned on applies on this camera: OFF where it has none. */
    @NonNull
    protected CameraView.StabilizationMode bestStabilizationMode() {
        return CameraView.StabilizationMode.OFF;
    }

    /**
     * Whether what's set now asks for a recording this backend can't make and the camera2 one
     * can, from this camera: the view then hands the camera to that backend until it's set back.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public boolean wantsCamera2Route() {
        return false;
    }

    /** The stabilization modes this camera has, always with OFF. */
    @NonNull
    public Set<CameraView.StabilizationMode> getSupportedStabilizationModes() {
        return Collections.singleton(CameraView.StabilizationMode.OFF);
    }

    /**
     * How much the camera reduces noise. An open camera without the level refuses it. Set while
     * closed, it is kept, and a lens that lacks it leaves its own, as AUTO does.
     */
    public void setNoiseReduction(@NonNull CameraView.ProcessingLevel level) {
        if (hasActiveCamera() && !getSupportedNoiseReductions().contains(level)) {
            Log.w(TAG, "Ignoring " + level + " noise reduction, which the active camera lacks");
            return;
        }
        mNoiseReduction = level;
    }

    @NonNull
    public CameraView.ProcessingLevel getNoiseReduction() {
        return mNoiseReduction;
    }

    /** The noise reduction levels this camera has, always with AUTO. */
    @NonNull
    public Set<CameraView.ProcessingLevel> getSupportedNoiseReductions() {
        return Collections.singleton(CameraView.ProcessingLevel.AUTO);
    }

    /**
     * How much the camera sharpens edges. An open camera without the level refuses it. Set while
     * closed, it is kept, and a lens that lacks it leaves its own, as AUTO does.
     */
    public void setSharpening(@NonNull CameraView.ProcessingLevel level) {
        if (hasActiveCamera() && !getSupportedSharpenings().contains(level)) {
            Log.w(TAG, "Ignoring " + level + " sharpening, which the active camera lacks");
            return;
        }
        mSharpening = level;
    }

    @NonNull
    public CameraView.ProcessingLevel getSharpening() {
        return mSharpening;
    }

    /** The sharpening levels this camera has, always with AUTO. */
    @NonNull
    public Set<CameraView.ProcessingLevel> getSupportedSharpenings() {
        return Collections.singleton(CameraView.ProcessingLevel.AUTO);
    }

    public synchronized boolean isStabilizationSupported() {
        return false;
    }

    public synchronized void setExposureCompensation(int exposureCompensation) {
        mExposureCompensation = exposureCompensation;
    }

    public synchronized int getExposureCompensation() {
        return mExposureCompensation;
    }

    public synchronized int getMinExposureCompensation() {
        return 0;
    }

    public synchronized int getMaxExposureCompensation() {
        return 0;
    }

    /** How many EV one exposure compensation index is worth, or 0 where there is none. */
    public synchronized float getExposureCompensationStep() {
        return 0f;
    }

    public synchronized boolean isExposureCompensationSupported() {
        return false;
    }

    /** Asks for a white balance preset. See {@link CameraView#setWhiteBalance}. */
    @MainThread
    public void setWhiteBalance(@NonNull CameraView.WhiteBalance whiteBalance) {
        if (mWhiteBalance != whiteBalance) {
            mWhiteBalance = whiteBalance;
            onWhiteBalanceChanged();
        }
    }

    /** The white balance preset asked for, whether or not the camera offers it. */
    @MainThread
    @NonNull
    public CameraView.WhiteBalance getWhiteBalance() {
        return mWhiteBalance;
    }

    /** The presets the open camera offers, which always include auto. */
    @MainThread
    @NonNull
    public Set<CameraView.WhiteBalance> getSupportedWhiteBalances() {
        return EnumSet.of(CameraView.WhiteBalance.AUTO);
    }

    /**
     * Asks for a colour temperature, or {@link CameraView#COLOR_TEMPERATURE_AUTO} for the preset.
     * See {@link CameraView#setColorTemperature}.
     */
    @MainThread
    public void setColorTemperature(int kelvin) {
        int temperature = Math.max(CameraView.COLOR_TEMPERATURE_AUTO, kelvin);
        if (mColorTemperature != temperature) {
            mColorTemperature = temperature;
            onWhiteBalanceChanged();
        }
    }

    /** The colour temperature asked for, as given, or 0 for the preset. */
    @MainThread
    public int getColorTemperature() {
        return mColorTemperature;
    }

    /** Asks for a tint to a colour temperature, held to -50 to 50. */
    @MainThread
    public void setColorTint(int tint) {
        int clamped = Math.max(-50, Math.min(50, tint));
        if (mColorTint != clamped) {
            mColorTint = clamped;
            onWhiteBalanceChanged();
        }
    }

    /** The tint asked for with a colour temperature. */
    @MainThread
    public int getColorTint() {
        return mColorTint;
    }

    /** Whether the open camera balances white for a colour temperature of the app's. */
    @MainThread
    public boolean isColorTemperatureSupported() {
        return false;
    }

    /** The warmest light the open camera balances for, in kelvin, or 0 where it can't. */
    @MainThread
    public int getMinColorTemperature() {
        return 0;
    }

    /** The coolest light the open camera balances for, in kelvin, or 0 where it can't. */
    @MainThread
    public int getMaxColorTemperature() {
        return 0;
    }

    /** Called when the preset, the colour temperature or the tint changes, to apply it. */
    @MainThread
    protected void onWhiteBalanceChanged() {}

    /**
     * Asks the lens to focus at a distance, in diopters, or {@link CameraView#FOCUS_DISTANCE_AUTO}
     * for autofocus. See {@link CameraView#setFocusDistance}.
     */
    @MainThread
    public void setFocusDistance(float diopters) {
        float distance = diopters < 0 || Float.isNaN(diopters)
                ? CameraView.FOCUS_DISTANCE_AUTO : diopters;
        if (Float.compare(mFocusDistance, distance) != 0) {
            mFocusDistance = distance;
            onFocusDistanceChanged();
        }
    }

    /** Where the app asked the lens to focus, as given, or the auto value. */
    @MainThread
    public float getFocusDistance() {
        return mFocusDistance;
    }

    /** Whether the app focuses by hand and the open camera can, so autofocus is off. */
    @MainThread
    public boolean isFocusManual() {
        return mFocusDistance != CameraView.FOCUS_DISTANCE_AUTO && isManualFocusSupported();
    }

    /** Whether the open camera's lens can be told a distance to focus at. */
    @MainThread
    public boolean isManualFocusSupported() {
        return false;
    }

    /** The open camera's closest focus, in diopters, or 0 for a fixed focus or none open. */
    @MainThread
    public float getMinimumFocusDistance() {
        return 0f;
    }

    /** Whether the open camera's focus distances are in diopters rather than only ordered. */
    @MainThread
    public boolean isFocusDistanceCalibrated() {
        return false;
    }

    /** Called when the focus distance asked for changes, for a backend to apply it. */
    @MainThread
    protected void onFocusDistanceChanged() {}

    /**
     * Holds auto-exposure and auto white balance where they have settled, or lets them run again.
     *
     * <p>A sweep holds them, so every frame of it is exposed and coloured alike. Left running,
     * they follow each part of the room as the phone turns, and the frames' outlines show
     * wherever the stitcher's gain compensation cannot quite undo it. Each backend applies it to
     * every repeating request, and again to a camera it reopens.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setExposureLocked(boolean locked) {
        synchronized (this) {
            if (mExposureLocked == locked) {
                return;
            }
            mExposureLocked = locked;
        }
        onLocksChanged();
    }

    /** Whether auto-exposure and auto white balance are being held. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean isExposureLocked() {
        return mExposureLocked;
    }

    /** Holds auto-exposure for the app, or lets it run again. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setAppExposureLocked(boolean locked) {
        synchronized (this) {
            if (mAppExposureLocked == locked) {
                return;
            }
            mAppExposureLocked = locked;
        }
        onLocksChanged();
    }

    /** Whether the app holds auto-exposure. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean isAppExposureLocked() {
        return mAppExposureLocked;
    }

    /** Holds auto white balance for the app, or lets it run again. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setAppWhiteBalanceLocked(boolean locked) {
        synchronized (this) {
            if (mAppWhiteBalanceLocked == locked) {
                return;
            }
            mAppWhiteBalanceLocked = locked;
        }
        onLocksChanged();
    }

    /** Whether the app holds auto white balance. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean isAppWhiteBalanceLocked() {
        return mAppWhiteBalanceLocked;
    }

    /** Holds focus for the app where it is, or lets it run again. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setAppFocusLocked(boolean locked) {
        synchronized (this) {
            if (mAppFocusLocked == locked) {
                return;
            }
            mAppFocusLocked = locked;
        }
        onLocksChanged();
    }

    /** Whether the app holds focus. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean isAppFocusLocked() {
        return mAppFocusLocked;
    }

    /**
     * Holds exposure and focus for a long press on the preview, or lets them go at the next tap.
     * Kept apart from the app's own locks, which a tap leaves alone.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setLongPressLocked(boolean locked) {
        synchronized (this) {
            if (mLongPressLocked == locked) {
                return;
            }
            mLongPressLocked = locked;
        }
        onLocksChanged();
    }

    /** Whether a long press holds exposure and focus. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean isLongPressLocked() {
        return mLongPressLocked;
    }

    /** Whether auto-exposure is held, for a sweep, the app or a long press. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean holdsAutoExposure() {
        return mExposureLocked || mAppExposureLocked || mLongPressLocked;
    }

    /** Whether auto white balance is held, for a sweep or the app. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean holdsAutoWhiteBalance() {
        return mExposureLocked || mAppWhiteBalanceLocked;
    }

    /** Whether focus is held, for the app or a long press. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean holdsFocus() {
        return mAppFocusLocked || mLongPressLocked;
    }

    /**
     * Called on the main thread when what is held changes, for the backend to apply to the open
     * camera. A camera that opens later applies whatever is held then.
     */
    @MainThread
    protected void onLocksChanged() {}

    /** Whether the open camera can hold auto white balance. False when no camera is open. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean canLockWhiteBalance() {
        return false;
    }

    /** Meters auto-exposure this way. See {@link CameraView#setMetering}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setMetering(@NonNull CameraView.Metering metering) {
        synchronized (this) {
            if (mMetering == metering) {
                return;
            }
            mMetering = metering;
        }
        onMeteringChanged();
    }

    /** How auto-exposure meters the scene. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @NonNull
    public synchronized CameraView.Metering getMetering() {
        return mMetering;
    }

    /** Called on the main thread when the metering changes, for the backend to apply. */
    @MainThread
    protected void onMeteringChanged() {}

    /**
     * The ways the open camera can meter: {@link CameraView.Metering#MATRIX} always, and the
     * others where it takes metering regions.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @NonNull
    public Set<CameraView.Metering> getSupportedMetering() {
        return Collections.singleton(CameraView.Metering.MATRIX);
    }

    /** Exposes at this ISO, or as worked out for {@link ManualExposure#AUTO_ISO}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setIso(int iso) {
        synchronized (this) {
            if (mIso == iso) {
                return;
            }
            mIso = iso;
        }
        onManualExposureChanged();
    }

    /** The ISO the app asked for, or {@link ManualExposure#AUTO_ISO}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized int getIso() {
        return mIso;
    }

    /** Exposes for this long, or as worked out for {@link ManualExposure#AUTO_TIME}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void setExposureTimeNanos(long nanos) {
        synchronized (this) {
            if (mExposureTimeNanos == nanos) {
                return;
            }
            mExposureTimeNanos = nanos;
        }
        onManualExposureChanged();
    }

    /** The exposure time the app asked for, in nanoseconds, or {@link ManualExposure#AUTO_TIME}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized long getExposureTimeNanos() {
        return mExposureTimeNanos;
    }

    /** Whether the app has fixed the ISO, the exposure time or both. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean isExposureManual() {
        return mIso != ManualExposure.AUTO_ISO || mExposureTimeNanos != ManualExposure.AUTO_TIME;
    }

    /**
     * Called on the main thread when the app fixes or frees the ISO or exposure time, for the
     * backend to apply. A camera that opens later applies whatever is asked then.
     */
    @MainThread
    protected void onManualExposureChanged() {}

    /** Whether the open camera takes an ISO and exposure time of the app's. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean isManualExposureSupported() {
        return false;
    }

    /** The lowest ISO the open camera takes, or 0. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public int getMinIso() {
        return 0;
    }

    /** The highest ISO the open camera takes, or 0. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public int getMaxIso() {
        return 0;
    }

    /** The shortest exposure time the open camera takes, in nanoseconds, or 0. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public long getMinExposureTimeNanos() {
        return 0;
    }

    /** The longest exposure time the open camera takes for a picture, in nanoseconds, or 0. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public long getMaxExposureTimeNanos() {
        return 0;
    }

    /**
     * The ISO the camera's own metering last chose, or 0 before it has or where the backend
     * cannot say, which a bracket steps its exposure from.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public int getMeteredIso() {
        return 0;
    }

    /** The exposure time the camera's own metering last chose, in nanoseconds, or 0. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public long getMeteredExposureTimeNanos() {
        return 0;
    }

    /**
     * Hands what the camera reports of a frame to the view's readings listener, at most four times
     * a second and only when something changed. Called on the main thread.
     */
    @MainThread
    protected final void onCaptureReadings(int iso, long exposureTimeNanos, float focusDistance,
            int colorTemperature) {
        long now = SystemClock.uptimeMillis();
        if (mLastReadings != null && now - mLastReadingsMillis < READINGS_INTERVAL_MILLIS) {
            return;
        }
        CameraReadings readings =
                new CameraReadings(iso, exposureTimeNanos, focusDistance, colorTemperature);
        if (readings.equals(mLastReadings)) {
            return;
        }
        mLastReadingsMillis = now;
        mLastReadings = readings;
        mView.onCameraReadings(readings);
    }

    /**
     * Called when the view starts or stops listening to the camera's readings, for a backend that
     * only asks the camera for its results while someone listens.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void onReadingsWanted() {}

    /** Whether the view has a readings listener, so a backend asks the camera for its results. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean wantsReadings() {
        return mView.hasCameraReadingsListener();
    }

    /**
     * Whether the open camera can hold its exposure when {@link #setExposureLocked} asks, which a
     * sweep's photo sphere metadata records. False when no camera is open.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean canLockExposure() {
        return false;
    }

    /**
     * Turns low-light boost off when the torch goes on, on every backend: each needs the
     * auto-exposure mode to itself.
     */
    public synchronized void setTorchEnabled(boolean enabled) {
        mTorchEnabled = enabled;
        if (enabled) {
            mLowLightBoostEnabled = false;
        }
    }

    public synchronized boolean isTorchEnabled() {
        return mTorchEnabled;
    }

    /** Turns the torch off when low-light boost goes on, for the same reason. */
    public synchronized void setLowLightBoostEnabled(boolean enabled) {
        mLowLightBoostEnabled = enabled;
        if (enabled) {
            mTorchEnabled = false;
        }
    }

    public synchronized boolean isLowLightBoostEnabled() {
        return mLowLightBoostEnabled;
    }

    public synchronized boolean isLowLightBoostSupported() {
        return false;
    }

    /** The colour range pictures are recorded in. See {@link CameraView.ColorSpace}. */
    private CameraView.ColorSpace mColorSpace = CameraView.ColorSpace.SRGB;

    /** The file a picture is written as. See {@link CameraView.PictureFormat}. */
    private CameraView.PictureFormat mPictureFormat = CameraView.PictureFormat.JPEG;

    /**
     * Whether this camera can record in a given colour range.
     *
     * <p>sRGB is always supported, because it is what a camera that has never heard of colour
     * spaces produces.</p>
     */
    public boolean isColorSpaceSupported(CameraView.ColorSpace colorSpace) {
        return colorSpace == CameraView.ColorSpace.SRGB;
    }

    public void setColorSpace(CameraView.ColorSpace colorSpace) {
        if (!isColorSpaceSupported(colorSpace)) {
            Log.w(TAG, "This camera cannot record in " + colorSpace);
            return;
        }
        mColorSpace = colorSpace;
    }

    public CameraView.ColorSpace getColorSpace() {
        return mColorSpace;
    }

    /**
     * Whether pictures can be written in a format now. While a photo mode is on, its pictures
     * are JPEGs: the camera's processing makes one, and so does the library's. The one exception
     * is the camera's own HDR, which can write Ultra HDR where the camera says so.
     */
    public final boolean isPictureFormatSupported(CameraView.PictureFormat format) {
        if (format != CameraView.PictureFormat.JPEG && isPhotoModeOn()) {
            return format == CameraView.PictureFormat.ULTRA_HDR && ownPhotoModeWritesUltraHdr();
        }
        return writesPictureFormat(format);
    }

    /**
     * Whether the camera's own photo mode, now on, writes Ultra HDR pictures: its HDR, on a
     * camera that lists a gain map beside it.
     */
    @AnyThread
    protected boolean ownPhotoModeWritesUltraHdr() {
        return false;
    }

    /**
     * Whether the active camera writes pictures in a format, photo modes aside. JPEG it always
     * can, and HEIF wherever the device has an HEVC encoder to rewrite the JPEG with, in sRGB:
     * the encoder takes the JPEG's colours as sRGB, so a wide-gamut picture stays a JPEG.
     */
    @AnyThread
    protected boolean writesPictureFormat(CameraView.PictureFormat format) {
        if (format == CameraView.PictureFormat.HEIF) {
            return getColorSpace() == CameraView.ColorSpace.SRGB && HeifPictures.isSupported();
        }
        return format == CameraView.PictureFormat.JPEG;
    }

    public void setPictureFormat(CameraView.PictureFormat format) {
        if (!isPictureFormatSupported(format)) {
            Log.w(TAG, "This camera cannot write " + format);
            return;
        }
        mPictureFormat = format;
    }

    public CameraView.PictureFormat getPictureFormat() {
        return mPictureFormat;
    }

    /**
     * The quality the camera's JPEG is written at: the highest where it is to be encoded as
     * HEIF, so the picture is compressed at the picture quality once, and otherwise the picture
     * quality.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public int stillJpegQuality() {
        return getPictureFormat() == CameraView.PictureFormat.HEIF
                && isPictureFormatSupported(CameraView.PictureFormat.HEIF)
                ? HEIF_SOURCE_QUALITY : getPictureQuality();
    }

    /**
     * The format the camera itself writes a picture in: HEIF is the camera's JPEG, rewritten
     * once written, so switching between the two needs no new session.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    protected static CameraView.PictureFormat capturedFormat(
            @NonNull CameraView.PictureFormat format) {
        return format == CameraView.PictureFormat.HEIF ? CameraView.PictureFormat.JPEG : format;
    }

    /**
     * Whether a picture can be taken while a recording is running.
     *
     * <p>Not every camera can hold a preview, a recording and a still at once; a LEGACY camera2
     * device guarantees nothing of the sort. Where it cannot, recording keeps working and the
     * picture is refused rather than the whole session being lost.</p>
     */
    public boolean isSnapshotWhileRecordingSupported() {
        return false;
    }

    /** See {@link CameraView#setVideoFrameRate}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized void setVideoFrameRate(@IntRange(from = 0) int framesPerSecond) {
        if (framesPerSecond < 0) {
            throw new IllegalArgumentException(
                    "Video frame rate cannot be negative: " + framesPerSecond);
        }
        mVideoFrameRate = framesPerSecond;
    }

    /** The frame rate the next recording is taken at, or 0 for the camera's own. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @IntRange(from = 0)
    public synchronized int getVideoFrameRate() {
        return mVideoFrameRate;
    }

    /**
     * The fixed frame rates the active camera records at, slowest first; empty for a backend or
     * a camera that lists none, or before one opens.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public List<Integer> getSupportedVideoFrameRates() {
        return Collections.emptyList();
    }

    /** See {@link CameraView#setVideoCodec}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized void setVideoCodec(@NonNull CameraView.VideoCodec codec) {
        mVideoCodec = codec;
    }

    /** The codec the next recording is encoded with. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @NonNull
    public synchronized CameraView.VideoCodec getVideoCodec() {
        return mVideoCodec;
    }

    /**
     * The codecs this backend records with on this device: always {@link
     * CameraView.VideoCodec#AUTO}, and each one it has an encoder for.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public Set<CameraView.VideoCodec> getSupportedVideoCodecs() {
        return VideoFormats.recordableCodecs();
    }

    /** See {@link CameraView#setVideoBitRate}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized void setVideoBitRate(@IntRange(from = 0) int bitsPerSecond) {
        if (bitsPerSecond < 0) {
            throw new IllegalArgumentException(
                    "Video bit rate cannot be negative: " + bitsPerSecond);
        }
        mVideoBitRate = bitsPerSecond;
    }

    /** The bit rate the next recording is encoded at, or 0 for the encoder's own. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @IntRange(from = 0)
    public synchronized int getVideoBitRate() {
        return mVideoBitRate;
    }

    /** See {@link CameraView#setTimecodeEnabled}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized void setTimecodeEnabled(boolean enabled) {
        mTimecodeEnabled = enabled;
    }

    /** Whether recordings carry a timecode. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized boolean isTimecodeEnabled() {
        return mTimecodeEnabled;
    }

    /** See {@link CameraView#setSlowMotionFrameRate}. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public synchronized void setSlowMotionFrameRate(@IntRange(from = 0) int framesPerSecond) {
        if (framesPerSecond < 0) {
            throw new IllegalArgumentException(
                    "Slow-motion frame rate cannot be negative: " + framesPerSecond);
        }
        mSlowMotionFrameRate = framesPerSecond;
    }

    /** The frame rate the next recording is taken at for slow motion, or 0 to record normally. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @IntRange(from = 0)
    public synchronized int getSlowMotionFrameRate() {
        return mSlowMotionFrameRate;
    }

    /**
     * The frame rates the active camera records slow motion at, slowest first; empty for a
     * backend or a camera that cannot.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public List<Integer> getSupportedSlowMotionFrameRates() {
        return Collections.emptyList();
    }

    /**
     * Whether the camera is configured and can be used right now.
     *
     * <p>A backend that opens synchronously is ready as soon as open() returns and says so here.
     * One that opens a device and configures a session - which is both of the modern ones - is
     * not, and reports through {@link #onCameraReady()} when it is. The difference matters
     * because it is what CameraView tells an app to enable its shutter button on.</p>
     */
    public boolean isCameraReady() {
        return true;
    }

    /**
     * Tells the view the camera can be used, which promotes it to open. Called whenever a session
     * is configured, so the library's background blur is checked against the camera it now has.
     */
    protected final void onCameraReady() {
        getView().onCameraReady();
        onMainThread(this::applyBlurFallback);
    }

    /**
     * The horizontal angle of view, in degrees, of the camera as it is currently configured.
     *
     * <p>Zero when the camera does not publish enough to work it out. Includes the effect of
     * zoom, because a zoomed camera sees less.</p>
     */
    public float getHorizontalFieldOfView() {
        return 0f;
    }

    /** The vertical angle of view, on the same terms as {@link #getHorizontalFieldOfView}. */
    public float getVerticalFieldOfView() {
        return 0f;
    }

    /**
     * Whether this backend can deliver frames to an analyzer.
     *
     * <p>True for the backends that can hand out a camera output surface, which is every one
     * built on camera2. The original Camera API cannot: it reports preview frames as bytes to a
     * callback, and the only way this library has to forward them is to draw them onto a
     * surface, which an ImageReader expecting YUV planes cannot accept.</p>
     */
    public boolean isFrameAnalysisSupported() {
        return true;
    }

    /**
     * Whether a {@link FrameStream} an app starts with these params gets this camera's frames.
     * Every camera that hands out an analysis surface does; one whose own readers take its frames
     * another way may still feed a stream, at a cost those readers have no need to pay.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public boolean isFrameStreamSupported(@NonNull FrameStream.Params params) {
        return isFrameAnalysisSupported();
    }

    /**
     * Whether this camera can follow a subject: it needs preview frames to find the subject in,
     * and an area it can be told to focus or meter on to keep the subject sharp and exposed.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean isSubjectTrackingSupported() {
        return false;
    }

    /**
     * Keeps focus and exposure on an area that moves, given as {@link #focus} takes it: -1000 to
     * 1000 across the sensor, in the sensor's own orientation.
     *
     * <p>Unlike {@link #focus}, nothing is announced and no reticle is drawn: the area follows a
     * subject several times a second, and the app hears about the subject instead. Null hands the
     * choice back to the camera.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    protected void setSubjectArea(@Nullable Rect area) {}

    /** What draws each camera frame on its way out, or null to leave the frames alone. */
    @Nullable private FrameRenderer mFrameRenderer;

    /** Who owns the texture the camera renders into, or null for the library's own. */
    @Nullable private CameraTextureProvider mCameraTextureProvider;

    /**
     * Whether this camera can draw its frames through a renderer or a texture provider on their
     * way to the preview, the recording and the pictures. One that cannot keeps both and shows its
     * own frames.
     */
    public boolean isFrameEffectSupported() {
        return false;
    }

    /**
     * Whether frames are being drawn now, for a renderer, a filter or a mask, in which case a
     * picture is drawn as the preview shows it and written as a JPEG.
     */
    protected boolean isDrawingFrames() {
        return false;
    }

    /** Sets what draws each frame, or null for the camera's own frames. */
    public void setFrameRenderer(@Nullable FrameRenderer renderer) {
        mFrameRenderer = renderer;
    }

    @Nullable
    public final FrameRenderer getFrameRenderer() {
        return mFrameRenderer;
    }

    /**
     * What draws the frames now: the library's background blur while it runs, nothing while the
     * camera's own photo mode is on, and otherwise the caller's renderer, which is kept either
     * way.
     */
    @Nullable
    protected final FrameRenderer getDrawingRenderer() {
        BackgroundBlur blur = mBlurFallback;
        if (blur != null) {
            return blur;
        }
        return isPhotoModeOn() ? null : mFrameRenderer;
    }

    /** The caller's texture provider, except while a photo mode is on, which keeps it unused. */
    @Nullable
    protected final CameraTextureProvider getDrawingTextureProvider() {
        return isPhotoModeOn() ? null : mCameraTextureProvider;
    }

    /**
     * Called on the main thread when {@link #getDrawingRenderer} or
     * {@link #getDrawingTextureProvider} may have changed without the caller setting either.
     */
    @MainThread
    protected void onFrameDrawingChanged() {}

    /** Sets who creates the texture the camera renders into. See {@link CameraTextureProvider}. */
    public void setCameraTextureProvider(@Nullable CameraTextureProvider provider) {
        mCameraTextureProvider = provider;
    }

    @Nullable
    public final CameraTextureProvider getCameraTextureProvider() {
        return mCameraTextureProvider;
    }

    /** Whether this camera can report the faces it is already tracking. */
    public boolean isFaceDetectionSupported() {
        return false;
    }

    /**
     * Asks the backend to start or stop reporting faces.
     *
     * @return whether the backend is now in the requested state. A backend with no face detection
     *     refuses to start, which CameraView reports to the caller rather than leaving a listener
     *     that never fires; stopping always succeeds.
     */
    protected boolean setFaceDetectionEnabled(boolean enabled) {
        return !enabled;
    }

    /**
     * Reports the faces the camera is tracking.
     *
     * @param faceToView maps a face's bounds onto the view, since the camera's coordinates are
     *     neither the view's nor the same across backends
     */
    protected final void onFacesDetected(
            @NonNull List<Face> faces, @NonNull Matrix faceToView) {
        onMainThread(() -> getView().onFacesDetected(faces, faceToView));
    }

    /** Whether this camera can be told what to focus on. */
    public boolean isFocusSupported() {
        return false;
    }

    /**
     * Reports a focus request the camera accepted.
     *
     * <p>Called by a backend once it has handed the request to the camera, rather than when one
     * arrives, so that nothing is reported for a camera that cannot focus. A request the camera
     * then fails to carry out is answered as not converged.</p>
     *
     * @param focusArea the area asked for, in the space {@link #focus} takes it in
     */
    protected final void onFocusRequested(@NonNull Rect focusArea) {
        // Translated here rather than in the view, because the orientation that relates the two
        // coordinate spaces is the backend's to answer and can change with the lens.
        RectF onView = TransformMath.viewArea(
                focusArea, getWidth(), getHeight(), getAreaOrientation(), isAreaMirrored(),
                getAreaFrame());
        onMainThread(() -> getView().onFocusRequested(onView));
    }

    /**
     * Reports what the camera made of the request last announced by {@link #onFocusRequested}.
     *
     * @param locked whether the camera reported that it converged
     */
    protected final void onFocusCompleted(boolean locked) {
        onMainThread(() -> getView().onFocusCompleted(locked));
    }

    /**
     * Runs something on the main thread, where every listener is documented to arrive.
     *
     * <p>Backends read results on whichever thread the camera delivers them on. Posting through a
     * Handler rather than View.post matters: a detached View queues its runnables until it is
     * attached again, which for a camera that is closing means never.</p>
     */
    private void onMainThread(@NonNull Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
            return;
        }
        new Handler(Looper.getMainLooper()).post(action);
    }

    /**
     * Places an anchor where the scene is under a point of the view, for a camera that is
     * tracking the room. Every other camera has nothing to place it in.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Nullable
    public ArAnchor addArAnchor(float x, float y) {
        return null;
    }

    /** Whether this camera measures how far away the scene is while it tracks the room. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public boolean isArDepthSupported() {
        return false;
    }

    /** Tells a camera tracking the room who hears of each frame; every other has none. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void setArFrameListener(@Nullable ArFrameData.Listener listener) {}

    /**
     * The surface under a point of the buffer, for a camera tracking the room; every other
     * camera finds none.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Nullable
    public ArFrameData.Hit hitTestArSurface(float s, float t) {
        return null;
    }

    /** Places an anchor at a pose, for a camera tracking the room; every other places none. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Nullable
    public ArAnchor addArAnchorAt(@NonNull float[] pose) {
        return null;
    }

    /**
     * Tells the view how AR is tracking, on the main thread and always posted, since the view may
     * end AR in answer and this can be called from inside opening the camera.
     */
    protected final void onArTrackingChanged(@NonNull CameraView.ArTracking tracking) {
        new Handler(Looper.getMainLooper()).post(
                () -> getView().onArTrackingChanged(this, tracking));
    }

    /**
     * Runs {@code then} on the main thread once the camera this module asked to open has opened
     * or failed to, or at once where no open is on its way. Only a backend that opens cameras on
     * a queue of its own can still have one on its way, and that open goes ahead even after the
     * module has let the camera go, taking the camera from whichever module was handed it
     * meanwhile.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void whenCameraSettled(@NonNull Runnable then) {
        then.run();
    }

    /** Takes back a {@code then} handed to {@link #whenCameraSettled} that hasn't run. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void cancelWhenCameraSettled(@NonNull Runnable then) {}

    /**
     * Lets go of whatever outlives a close, for a camera the view is done with. Called once the
     * camera is closed.
     */
    @MainThread
    protected void release() {}

    /**
     * Takes on every setting the app made on another camera, for one that stands in for it.
     * Called before this camera opens, so each is read as it would be had the app set it here.
     */
    @MainThread
    void copySettingsFrom(@NonNull ICameraModule other) {
        mQuality = other.mQuality;
        mPictureQuality = other.mPictureQuality;
        mMaxVideoDuration = other.mMaxVideoDuration;
        mMaxVideoSize = other.mMaxVideoSize;
        mFlash = other.mFlash;
        mDynamicRange = other.mDynamicRange;
        synchronized (other) {
            synchronized (this) {
                mPhotoMode = other.mPhotoMode;
                mPhotoModeOwnOnly = other.mPhotoModeOwnOnly;
            }
        }
        mStabilizationEnabled = other.mStabilizationEnabled;
        mStabilizationMode = other.mStabilizationMode;
        mVideoFrameRate = other.mVideoFrameRate;
        mSlowMotionFrameRate = other.mSlowMotionFrameRate;
        mExposureCompensation = other.mExposureCompensation;
        mTorchEnabled = other.mTorchEnabled;
        mLowLightBoostEnabled = other.mLowLightBoostEnabled;
        mShutterSoundEnabled = other.mShutterSoundEnabled;
        mSounds.setShutterSound(other.mSounds.getShutterSound());
        mOnImageCapturedListener = other.mOnImageCapturedListener;
        mOnVideoCapturedListener = other.mOnVideoCapturedListener;
        mMatchPreviewAspectRatio = other.mMatchPreviewAspectRatio;
        mColorSpace = other.mColorSpace;
        mPictureFormat = other.mPictureFormat;
        mFrameRenderer = other.mFrameRenderer;
        mCameraTextureProvider = other.mCameraTextureProvider;
    }

    public boolean hasFlash() {
        return false;
    }

    public void setMatchPreviewAspectRatio(boolean enabled) {
        mMatchPreviewAspectRatio = enabled;
    }

    public boolean isMatchPreviewAspectRatioEnabled() {
        return mMatchPreviewAspectRatio;
    }

    /** The shape pictures and recordings are taken in. See {@link CameraView.AspectRatio}. */
    public void setAspectRatio(@NonNull CameraView.AspectRatio aspectRatio) {
        mAspectRatio = aspectRatio;
    }

    @NonNull
    public CameraView.AspectRatio getAspectRatio() {
        return mAspectRatio;
    }

    /**
     * The long side over the short of the shape asked for, such as 4/3, or 0 where none was and
     * the shape follows the view's, or nothing.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public float outputRatio() {
        switch (mAspectRatio) {
            case RATIO_4_3:
            case RATIO_1_1:
                // A square is cropped from a 4:3 picture.
                return 4f / 3;
            case RATIO_16_9:
                return 16f / 9;
            default:
                return 0;
        }
    }

    /**
     * Whether pictures and recordings take the view's shape: {@link CameraView.AspectRatio#VIEW},
     * or {@link CameraView.AspectRatio#AUTO} with the preview's aspect ratio matched.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public boolean matchesViewShape() {
        return mAspectRatio == CameraView.AspectRatio.VIEW
                || (mAspectRatio == CameraView.AspectRatio.AUTO && mMatchPreviewAspectRatio);
    }

    public void pause() {}

    public void resume() {}

    public boolean isPaused() {
        return false;
    }

    public Parcelable onSaveInstanceState() {
        return null;
    }

    public void onRestoreInstanceState(Parcelable savedState) {}

    /**
     * Re-aims the preview at the view's new bounds.
     *
     * <p>Called for every layout pass that changed the size, so it has to be cheap: adjusting a
     * transform, not reconfiguring a camera. Anything that costs a session belongs in
     * {@link #onLayoutSettled}.</p>
     */
    public void onLayoutChanged() {}

    /**
     * Called once the view's size has stopped changing, when reconfiguring is worth its cost.
     *
     * <p>A rotation, a window being dragged to a new size, a foldable opening and a Compose
     * layout arriving at its answer all produce a run of layout passes at different sizes.</p>
     */
    public void onLayoutSettled() {}

    /**
     * Called on the main thread when the device's screen turns while the camera is open, which a
     * half turn does without any layout pass. Re-aims the preview for the new rotation, as a
     * layout pass does; a backend that fixed something by the rotation when it opened changes
     * that too.
     */
    public void onDeviceTurned() {
        onLayoutChanged();
    }

    /**
     * Called on the main thread each time the view shows a new preview frame. The old camera API's
     * burst waits for one before asking for its next picture.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void onPreviewFrameShown() {}

    /**
     * Called by the view as it takes each new preview frame, before it draws it, so that a
     * transform waiting for a new buffer's first frame is drawn with it.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public final void dispatchPreviewFrameShown() {
        mPreviewTransition.onFrameShown();
        onPreviewFrameShown();
    }

    /**
     * Whether the frames reaching the preview come from the camera as it was last configured, so
     * the next one shown can be told as the preview starting.
     *
     * <p>A backend that closes one camera before it configures the next has nothing else streaming
     * into the view, and says yes. One that binds the next while the last streams on into the view
     * until it closes says no until the next has begun capturing.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean isPreviewStreaming() {
        return true;
    }

    public void setOnImageCapturedListener(CameraView.OnImageCapturedListener l) {
        mOnImageCapturedListener = l;
    }

    public CameraView.OnImageCapturedListener getOnImageCapturedListener() {
        return mOnImageCapturedListener;
    }

    public void setOnVideoCapturedListener(CameraView.OnVideoCapturedListener l) {
        mOnVideoCapturedListener = l;
    }

    public CameraView.OnVideoCapturedListener getOnVideoCapturedListener() {
        return mOnVideoCapturedListener;
    }

    public static int getRelativeImageOrientation(int displayRotation, int sensorOrientation, boolean isFrontFacing, boolean compensateForMirroring) {
        int result;
        if (isFrontFacing) {
            result = (sensorOrientation + displayRotation) % 360;
            if (compensateForMirroring) {
                result = (360 - result) % 360;
            }
        } else {
            result = (sensorOrientation - displayRotation + 360) % 360;
        }
        if (DEBUG) {
            Log.d(TAG, String.format("getRelativeImageOrientation: displayRotation=%s, "
                            + "sensorOrientation=%s, isFrontFacing=%s, compensateForMirroring=%s, "
                            + "result=%s",
                    displayRotation, sensorOrientation, isFrontFacing, compensateForMirroring, result));
        }
        return result;
    }
}
