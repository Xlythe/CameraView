package com.xlythe.view.camera.x;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.location.Location;
import android.media.CamcorderProfile;
import android.media.EncoderProfiles;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Display;
import android.view.Surface;
import android.view.View;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraControl;
import androidx.camera.camera2.interop.Camera2CameraControl;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.CaptureRequestOptions;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.camera2.interop.SessionConfigCamera2Configurator;
import androidx.camera.core.CameraEffect;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.ExperimentalLensFacing;
import androidx.camera.core.ExtendableBuilder;
import androidx.camera.core.ExperimentalZeroShutterLag;
import androidx.camera.core.ExtendableBuilder;
import androidx.camera.core.DynamicRange;
import androidx.camera.core.ExposureState;
import androidx.camera.core.CameraInfoUnavailableException;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.CameraState;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.FocusMeteringResult;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.MirrorMode;
import androidx.camera.core.Preview;
import androidx.camera.core.ResolutionInfo;
import androidx.camera.core.SurfaceOrientedMeteringPointFactory;
import androidx.camera.core.SurfaceRequest;
import androidx.camera.core.SessionConfig;
import androidx.camera.core.UseCase;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ViewPort;
import androidx.camera.core.ZoomState;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.ExperimentalMimeTypeApi;
import androidx.camera.video.ExperimentalPersistentRecording;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapabilities;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.extensions.ExtensionMode;
import androidx.camera.extensions.ExtensionsManager;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewTreeLifecycleOwner;

import com.google.common.util.concurrent.ListenableFuture;
import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraErrors;
import com.xlythe.view.camera.CameraLens;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.DngWriter;
import com.xlythe.view.camera.Exif;
import com.xlythe.view.camera.ExifCaptureParameters;
import com.xlythe.view.camera.ExifNoRoomException;
import com.xlythe.view.camera.Face;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.HdrStreams;
import com.xlythe.view.camera.CameraXBarcodeAnalyzer;
import com.xlythe.view.camera.CameraXFrameAnalyzer;
import com.xlythe.view.camera.CameraXSegmentationAnalyzer;
import com.xlythe.view.camera.SegmentationAnalyzer;
import com.xlythe.view.camera.CameraXTextAnalyzer;
import com.xlythe.view.camera.FaceTracker;
import com.xlythe.view.camera.Barcode;
import com.xlythe.view.camera.Burst;
import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.TimeLapse;
import com.xlythe.view.camera.gl.GlMath;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.HdrFrameRenderer;
import com.xlythe.view.camera.FrameCalibration;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.LensGeometry;
import com.xlythe.view.camera.LensOptics;
import com.xlythe.view.camera.LensShifts;
import com.xlythe.view.camera.ManualExposure;
import com.xlythe.view.camera.MeteringAreas;
import com.xlythe.view.camera.OpenCameras;
import com.xlythe.view.camera.PendingPicture;
import com.xlythe.view.camera.PermissionChecker;
import com.xlythe.view.camera.RawCapturePairer;
import com.xlythe.view.camera.TransformMath;
import com.xlythe.view.camera.VideoFormats;
import com.xlythe.view.camera.WhiteBalanceRequest;
import com.xlythe.view.camera.ZoomMath;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.stream.MotionPhotoRecorder;
import com.xlythe.view.camera.stream.RenderedMotionInput;
import com.xlythe.view.camera.stream.VideoRecorder;
import com.xlythe.view.camera.text.TextRecognizer;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import kotlin.Unit;

/** A CameraView backend implemented with CameraX. */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public class CameraXModule extends ICameraModule implements LifecycleOwner {
    /** Maximum time CameraX may take to report a still-image terminal callback. */
    private static final long IMAGE_CAPTURE_TIMEOUT_MILLIS = 15_000;
    /**
     * How many burst pictures are handed to CameraX at once. It takes them one after another, and
     * with a few queued the next is always waiting when one is captured, while it is still saved.
     * A drawn burst asks for one at a time, since each drawing is a full-size bitmap until it is
     * written.
     */
    static final int BURST_PICTURES_IN_FLIGHT = 3;
    /**
     * How many RAW frames, and how many results, may wait to be paired. Captures are taken one at
     * a time here, so the second slot only covers one left behind by a capture CameraX abandoned.
     */
    private static final int MAX_PENDING_RAW = 2;
    /** Maximum time CameraX may take to emit the recording Start event. */
    private static final long RECORDING_START_TIMEOUT_MILLIS = 15_000;
    /** Maximum time CameraX may take to emit Finalize after a stop request. */
    private static final long RECORDING_FINALIZE_TIMEOUT_MILLIS = 10_000;
    /**
     * Maximum time CameraX may take to emit Finalize once the camera has let go of a recording
     * that reached {@link #RECORDING_FINALIZE_TIMEOUT_MILLIS}.
     */
    private static final long UNBOUND_RECORDING_FINALIZE_TIMEOUT_MILLIS = 3_000;
    /** Delay allowing a removed stream surface to settle before restoring stabilization. */
    private static final long STREAM_RECONFIGURE_DELAY_MILLIS = 500;
    /**
     * How long after the last layout pass a waiting aspect ratio binds without a settle. Longer
     * than CameraView's settle delay, so a resize that does change the bounds settles first.
     */
    private static final long RATIO_FALLBACK_MILLIS = 200;
    /**
     * How long a bound camera's auto-exposure and white balance run before a hold keeps them,
     * since CameraX says nothing of when they settle.
     */
    private static final long SETTLE_MILLIS = 1_500;
    /**
     * How long another module handed the camera waits for a bound camera's open to come through
     * before taking it anyway. A lens switch on a phone that can't keep both lenses open queues
     * the new lens's open behind the old one's close, which took 400 ms on a Galaxy S25 Ultra.
     */
    private static final long CAMERA_SETTLE_DEADLINE_MILLIS = 3_000;
    /** How long CameraX's focus-and-metering action stands before it cancels itself. */
    private static final long TAP_AUTO_CANCEL_MILLIS = 5_000;
    /**
     * How long after asking for the display surface CameraX may be handed it. It gives up on a
     * surface it hasn't been handed 5 s after it starts setting the camera up, which is about
     * when it asks; the margin is for the surface to get from the main thread to it.
     */
    static final long LATE_DISPLAY_SURFACE_MILLIS = 4_500;
    /** The frame rate a time-lapse plays back at, which CameraX records at unless told otherwise. */
    private static final int TIME_LAPSE_FRAME_RATE = 30;
    /** A frame at 30 frames a second, in nanoseconds. */
    private static final long THIRTIETH_NANOS = 33_333_333L;
    /** The longest a frame is exposed for a manual exposure: a fifteenth of a second. */
    private static final long PREVIEW_FRAME_NANOS = 66_666_667L;
    /**
     * Whether the bind's options hold a picture's exposure, longer than a preview frame, until
     * that picture settles. Main thread.
     */
    private boolean mLongExposureApplied;

    /** Internal CameraX lifecycle states, serialized on the main thread. */
    private enum State { CLOSED, SUSPENDED, WAITING_FOR_PROVIDER, BINDING, OPEN, RECORDING, STOPPING, ERROR }

    /** Main-thread handler used for all mutable backend state and recording timeouts. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** Monitor guarding snapshots read from arbitrary caller threads. */
    private final Object mSnapshotLock = new Object();
    /** Main-thread executor required by CameraX binding and callback APIs. */
    private final Executor mMainExecutor;
    /** Stable lifecycle owner used even when CameraView is hosted by a plain Activity. */
    private final LifecycleRegistry mLifecycleRegistry = new LifecycleRegistry(this);
    /** Receives attachment changes so an open request cannot retain a detached camera. */
    private final View.OnAttachStateChangeListener mAttachStateListener =
            new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) {
                    onHostAttachmentChanged(true);
                }

                @Override public void onViewDetachedFromWindow(View view) {
                    onHostAttachmentChanged(false);
                }
            };
    /** Receives host lifecycle transitions when a view-tree lifecycle owner is available. */
    private final LifecycleEventObserver mHostLifecycleObserver =
            (source, event) -> onHostLifecycleChanged(source);
    /** Tracks start, stop, and destruction for a plain Activity without a LifecycleOwner. */
    private final Application.ActivityLifecycleCallbacks mActivityLifecycleCallbacks =
            new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(
                        @NonNull Activity activity, @Nullable Bundle state) {}
                @Override public void onActivityStarted(@NonNull Activity activity) {
                    onHostActivityStartedChanged(activity, true);
                }
                @Override public void onActivityResumed(@NonNull Activity activity) {}
                @Override public void onActivityPaused(@NonNull Activity activity) {}
                @Override public void onActivityStopped(@NonNull Activity activity) {
                    onHostActivityStartedChanged(activity, false);
                }
                @Override public void onActivitySaveInstanceState(
                        @NonNull Activity activity, @NonNull Bundle state) {}
                @Override public void onActivityDestroyed(@NonNull Activity activity) {
                    if (activity != mHostActivity) return;
                    onHostActivityStartedChanged(activity, false);
                    activity.getApplication().unregisterActivityLifecycleCallbacks(this);
                    mHostActivity = null;
                    closeOnMainThread();
                    destroyOnMainThread();
                }
            };

    /** The single provider future and single listener used for this backend instance. */
    private final ListenableFuture<ProcessCameraProvider> mCameraProviderFuture;
    /** Asks the camera service for characteristics the main thread mustn't wait for. */
    private static final Executor CHARACTERISTICS_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "CameraView-Characteristics");
                thread.setDaemon(true);
                return thread;
            });
    /**
     * Hands zoom requests to CameraX off the main thread, in the order they were made. In a photo
     * mode of the camera's own, CameraX reads the mode's zoom range over binder for each one.
     */
    private static final Executor ZOOM_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "CameraView-Zoom");
                thread.setDaemon(true);
                return thread;
            });
    /** Each camera's characteristics, fetched off the main thread. */
    private final CameraCharacteristicsCache mCharacteristics;
    /**
     * Whether the first fetch of every camera's characteristics has finished, which the
     * provider waits for. Main thread.
     */
    private boolean mCharacteristicsFetched;
    /** Whether the provider is ready and waits for that fetch. Main thread. */
    private boolean mProviderAwaitsCharacteristics;
    /** The cameras whose characteristics the main thread is having fetched. Main thread. */
    private final Set<String> mCharacteristicsRequested = new HashSet<>();
    /** Ordered custom stream providers requested by VideoStream instances. */
    private final Set<VideoRecorder.SurfaceProvider> mSurfaceProviders = new LinkedHashSet<>();
    /** Custom Preview use cases in the currently bound atomic use-case group. */
    private final Map<VideoRecorder.SurfaceProvider, Preview> mBoundStreamPreviews = new LinkedHashMap<>();
    /** The custom stream surfaces CameraX still holds, so a detach can wait for their release. */
    private final StreamSurfaceReleases mStreamSurfaceReleases = new StreamSurfaceReleases();
    /**
     * The preview surfaces CameraX still holds on the view's texture, so a closed view keeps its
     * texture until they are released. Main thread only.
     */
    private final DisplaySurfaceReleases mDisplaySurfaceReleases = new DisplaySurfaceReleases();
    /** Every use case currently bound by this module, and therefore safe for it to unbind. */
    private final List<UseCase> mBoundUseCases = new ArrayList<>();
    /**
     * The SessionConfig the bound use cases went in through, or null when they were bound as a
     * list. CameraX lets use cases go only the way they were bound: unbinding them one by one
     * from a SessionConfig does nothing, and the next bind is refused.
     */
    @Nullable private SessionConfig mBoundSessionConfig;
    /** Plain Activity containing CameraView when it does not expose a LifecycleOwner. */
    @Nullable private Activity mHostActivity;
    /** Last started/stopped state reported by the plain Activity host. */
    private boolean mHostActivityStarted = true;
    /** Current view-tree lifecycle owner, or null for plain Activity/application hosts. */
    @Nullable private LifecycleOwner mHostLifecycleOwner;
    /** CameraState source currently observed for runtime failures. */
    @Nullable private LiveData<CameraState> mObservedCameraState;
    /** Generation-scoped observer installed on the active CameraState source. */
    @Nullable private Observer<CameraState> mCameraStateObserver;
    /**
     * Fails the observed camera's recovery from a fatal error if the camera hasn't opened within
     * {@link CameraRecovery#DEADLINE_MILLIS}; null while no recovery is under way. Main thread.
     */
    @Nullable private Runnable mRecoveryDeadline;
    /**
     * Fails the observed camera as busy if it hasn't opened within
     * {@link BusyCameraRetry#WINDOW_MILLIS} of CameraX first reporting another client holds it;
     * null while it isn't reported busy. Main thread.
     */
    @Nullable private Runnable mBusyDeadline;
    /** The last busy error the observed camera reported, while it is busy. Main thread. */
    @Nullable private CameraState.StateError mBusyError;
    /**
     * Whether the bound camera's open is still on its way: from a bind until CameraX reports the
     * camera open or closed, the use cases are unbound, or {@link #CAMERA_SETTLE_DEADLINE_MILLIS}
     * has passed. CameraX opens cameras on a queue of its own, and an open queued there goes
     * ahead even once the use cases asking for it are unbound. Main thread.
     */
    private boolean mCameraUnsettled;
    /** What runs once the bound camera's open has come through, in order. Main thread. */
    private final List<Runnable> mWhenCameraSettled = new ArrayList<>();
    /** Gives up waiting for the bound camera's open, once posted. */
    private final Runnable mCameraSettleDeadline = () -> {
        if (mCameraUnsettled) {
            Log.w(TAG, "CameraX hasn't opened the camera within "
                    + CAMERA_SETTLE_DEADLINE_MILLIS + " ms; handing it over anyway");
        }
        settleCamera();
    };
    /** CameraX provider after its asynchronous initialization completes. */
    @Nullable private ProcessCameraProvider mCameraProvider;
    /** Whether CameraX has been asked for its extension manager. Main thread. */
    private boolean mExtensionsRequested;
    /** CameraX vendor extension manager after initialization. */
    @Nullable private ExtensionsManager mExtensionsManager;
    /** Whether the selector last chosen runs the camera's own photo mode. Main thread. */
    private boolean mBindsOwnPhotoMode;
    /** Camera returned by the latest successful atomic bind. */
    @Nullable private Camera mActiveCamera;
    /** Display Preview in the latest successful bind. */
    @Nullable private Preview mPreview;
    /** Still-image use case in the latest successful bind. */
    @Nullable private ImageCapture mImageCapture;
    /** Native barcode-analysis use case in the latest successful bind. */
    @Nullable private ImageAnalysis mImageAnalysis;
    /** Native CameraX barcode analyzer while scanning is requested. */
    @Nullable private CameraXFrameAnalyzer mFrameAnalyzer;
    /** Single-thread executor owned by the active native barcode analyzer. */
    @Nullable private ExecutorService mAnalysisExecutor;
    /**
     * The analysis feeding a frame stream in the latest successful bind, where a frame stream
     * holds the analysis slot (see {@link #streamToAnalyze}).
     */
    @Nullable private StreamAnalysis mStreamAnalysis;
    /**
     * Where a frame stream's analysis hands its frames over. Its one thread ends when idle, so
     * nothing has to shut it down, and CameraX can never find it refusing work.
     */
    private final Executor mStreamAnalysisExecutor = newStreamAnalysisExecutor();
    /** Video use case while a recording is being prepared, recorded, or finalized. */
    @Nullable private VideoCapture<Recorder> mVideoCapture;
    /** Active CameraX recording; cleared only by its Finalize event. */
    @Nullable private Recording mVideoRecording;
    /** The ISO the camera's own metering last chose, or 0 before it has. Main thread. */
    private int mMeteredIso;
    /** The exposure time it last chose, in nanoseconds, or 0 before it has. Main thread. */
    private long mMeteredTimeNanos;
    /**
     * Whether {@link #mVideoRecording} is paused. Meaningful only while there is one, and
     * cleared as the next starts.
     */
    private boolean mRecordingPaused;
    /** Output file associated with the active recording. */
    @Nullable private File mVideoFile;
    /** Whether the active recording reached its Start event, so its end deserves a tone. */
    private boolean mVideoStarted;
    /**
     * Whether the active recording was started persistent, so CameraX carries it on while its
     * VideoCapture is bound again: to another camera, or to this one beside a stream.
     */
    private boolean mPersistent;
    /**
     * The quality the active recording's Recorder was built for, which it keeps on the other
     * camera, whatever the view's quality has moved on to since; null before the first recording.
     * Read only while a recording runs. Main thread.
     */
    @Nullable private CameraView.Quality mRecordingQuality;
    /**
     * The shape the active recording's Recorder was built in: the one asked for, or AUTO where
     * CameraX could record only in its own. Null before the first recording; read only while a
     * recording runs. Main thread.
     */
    @Nullable private CameraView.AspectRatio mRecordingAspectRatio;
    /**
     * Whether a bind is being made under a persistent recording, which keeps it going: a lens
     * switch's, binding the other camera, or one binding an effect to copy frames from for a
     * stream attached during it. These are the binds a recording lets through.
     */
    private boolean mBindingUnderRecording;
    /** Whether the bind under the recording is for a stream attached during it. */
    private boolean mTakingInStreams;
    /**
     * The streams attached during the recording, which no bind under it binds an output for:
     * on most cameras CameraX would share a stream to hold one, which it can't start under a
     * running recording. Frames to analyze among them are copied through GL instead (see
     * {@link #copyStreamsUnderRecording}); the rest wait for the recording to end. Emptied as
     * each recording starts and ends. Main thread.
     */
    private final List<VideoRecorder.SurfaceProvider> mStreamsAttachedDuringRecording =
            new ArrayList<>();
    /**
     * What feeds a stream attached during the recording with copied frames, or null. Main
     * thread.
     */
    @Nullable private GlFrameFeed mGlFeed;
    /** The copy {@link #mGlFeed} is fed by now, or null while none is drawn. Main thread. */
    @Nullable private GlFrameFeed.Copy mGlCopy;
    /** The effect whose render thread draws {@link #mGlCopy}, or null. Main thread. */
    @Nullable private FrameEffect mGlCopySource;
    /**
     * The effect of ours the last bind gave every frame of a camera stream to, which frames for
     * a stream attached during a recording are copied from, or null where it gave them to none.
     * Main thread.
     */
    @Nullable private FrameEffect mFramesSource;
    /** Whether {@link #mFramesSource}'s frames are the recording's own stream's. Main thread. */
    private boolean mFramesFromRecordingStream;
    /**
     * An effect on the preview alone, bound under a recording only so that its frames can be
     * copied for a stream attached during it, where no effect of ours gets them otherwise, or
     * null. Main thread.
     */
    @Nullable private FrameEffect mCopyHost;
    /** Latest CameraX preview transformation metadata. */
    @Nullable private SurfaceRequest.TransformationInfo mTransformationInfo;
    /** The largest still a camera streaming beside another is promised: s1440p. */
    private static final Size CONCURRENT_STILL_SIZE = new Size(1920, 1440);

    /**
     * Whether another CameraView streams a camera beside this one's. CameraX then binds both in
     * one call, each with its preview and one output, at the sizes cameras streaming together
     * are promised.
     */
    private boolean mBesideOthers;
    /**
     * Whether this view asked to bind again while the view beside it recorded, and waits for that
     * recording to end: binding together unbinds both cameras, which would end it.
     */
    private boolean mBindHeld;
    /** Whether a bind that waits was asked for by a caller to whom a failure is reported. */
    private boolean mBindHeldReportsFailure;

    /** How this module takes part in the process-wide record of open cameras. */
    private final OpenCameras.Holder mHolder = new OpenCameras.Holder() {
        @Override
        public void onCompanyChanged(boolean hasCompany) {
            mBesideOthers = hasCompany;
            if (!hasCompany) {
                // CameraX unbinds nothing less than everything while two cameras are bound
                // together. The view that left has done so, unless it went without a word.
                ConcurrentBinding.dissolve(mCameraProvider);
            }
            // Bound again with use cases sized for company, or for none: alone, as the only
            // camera; with company, still alone until the newcomer binds the two together.
            if (mOpenRequested && !isRecordingUnderWay() && !mPaused) reconcileUseCases(false);
        }

        @Override
        public boolean canShare() {
            // A recording keeps the sizes it started with until it ends.
            return mBesideOthers || mVideoCapture == null;
        }

        @Override
        public boolean holdsCamera() {
            return CameraXModule.this.holdsCamera();
        }
    };

    /** How this module's camera is bound beside another view's. */
    private final ConcurrentBinding.Member mMember = new ConcurrentBinding.Member() {
        @NonNull
        @Override
        public LifecycleOwner lifecycleOwner() {
            return CameraXModule.this;
        }

        @Override
        public void onRebound(@NonNull Camera camera) {
            adoptReboundCamera(camera);
        }

        @Override
        public boolean holdsCamera() {
            // Bound together only while it streams beside another; a camera the newest open
            // took, or one that went, is out.
            return CameraXModule.this.holdsCamera() && OpenCameras.hasCompany(mHolder);
        }

        @Override
        public boolean isRecording() {
            return mVideoCapture != null;
        }

        @Override
        public void onBindAllowed() {
            // Posted, because it is told from inside another view's bind.
            mMainHandler.post(CameraXModule.this::bindHeld);
        }
    };

    /**
     * The resolution of the preview whose transform was last put on screen. Unlike
     * {@link #mPreviewResolution} it outlives an unbind, so a rebind can be measured from it.
     */
    @Nullable private Size mShownPreviewResolution;
    /** That preview's transformation info, kept for the same reason. */
    @Nullable private SurfaceRequest.TransformationInfo mShownTransformationInfo;
    /**
     * How the recording under way is made in slow motion, or null for an ordinary one. Set as a
     * slow-motion recording starts, and bound as a session of its own; see
     * {@link #bindSlowMotion}.
     */
    @Nullable private CameraXSlowMotion.Choice mSlowMotion;

    /**
     * What the back camera records slow motion at, asked of CameraX once and kept, since the
     * answer belongs to the lens and asking builds a session per quality. Null until asked.
     */
    @Nullable private Map<Quality, Set<Range<Integer>>> mSlowMotionRanges;

    /** The GL effect every frame passes through, while a caller has asked for one. */
    @Nullable private FrameEffect mFrameEffect;
    /**
     * An effect replaced by one made for another HDR setting, whose context could or couldn't
     * draw HLG; let go after the next unbind, once CameraX has stopped drawing into it.
     */
    @Nullable private FrameEffect mRetiredFrameEffect;
    /**
     * The lenses, front or back, that would not bind a motion photo's preview beside the others,
     * so they are not asked again while this module lives.
     */
    private final Set<Boolean> mMotionPhotoRefusals = new HashSet<>();

    /**
     * Which frames the recording being made keeps, while it is a time-lapse; null otherwise. Set
     * before the time-lapse's bind, which binds an effect on the preview to draw it from.
     *
     * <p>A time-lapse is drawn through GL, because an encoder records every frame it is given at
     * the moment it was taken. A render thread keeps one frame in many and stamps them a frame
     * interval apart; see {@link #mOwnRecording}.</p>
     */
    @Nullable private TimeLapse mTimeLapse;

    /**
     * The size a recording of ours at the camera's own pace is recorded at on the camera it
     * started on, which the preview streams at while it runs so that its frames go into the file
     * unscaled; null otherwise. Set before the recording's bind: see {@link OwnRecording}.
     */
    @Nullable private Size mOwnRecordingSize;

    /**
     * The frames a second a recording of ours at the camera's own pace is written at, which the
     * preview it is drawn from is held to, as CameraX holds a Recorder's stream; 0 otherwise.
     */
    private int mOwnRecordingFrameRate;

    /**
     * Whether every recording that could be drawn into an encoder of ours is, rather than only
     * one whose size the other camera lacks: for tests on phones whose cameras record alike.
     */
    @VisibleForTesting
    static boolean sOwnRecordingForced;

    /**
     * The cameras, qualities and shapes (see {@link #sharingKey}) a recording drawn through
     * {@link #mRecordingHost} was last found to share one stream with the preview in, in this
     * process. CameraX draws such a recording twice: its sharing node draws it, then our host
     * does. So later ones are drawn into an encoder of ours from the preview's stream, once. Kept
     * in memory alone, and forgotten when such a recording is found not to share. Guarded by
     * itself.
     */
    private static final Set<String> sSharedStreams = new HashSet<>();

    /**
     * The time-lapse being recorded, into an encoder of ours rather than CameraX's Recorder; null
     * otherwise. The render thread of the effect on the preview draws the frames it keeps from
     * the preview's stream, as Camera2's renderer draws them, and draws the other camera's into
     * the same encoder through a lens switch. See {@link OwnRecording}.
     */
    @Nullable private OwnRecording mOwnRecording;

    /**
     * The display's rotation when {@link #mOwnRecording} started, which every camera it is drawn
     * from has its frames turned for, to match the file's tag.
     */
    private int mOwnRecordingDisplayRotation;

    /**
     * The pipeline a time-lapse is drawn through when no caller has asked for one: a render thread
     * with no renderer, bound on the preview for as long as the recording. Null otherwise,
     * including while {@link #mFrameEffect} draws the time-lapse itself.
     */
    @Nullable private FrameEffect mTimeLapseHost;

    /**
     * The pipeline an SDR recording is drawn through where CameraX would otherwise draw it through
     * its own (see {@link #routesRecordingThroughHost}): a render thread with no renderer, up for
     * as long as the recording's bind. Null otherwise, including while {@link #mFrameEffect} or a
     * time-lapse draws the recording.
     */
    @Nullable private FrameEffect mRecordingHost;

    /**
     * Set once GL has failed here, after which this backend reports no effects and stops trying.
     *
     * <p>Latched rather than retried because the two ways it fails are both properties of the
     * device: a driver that will not give us a context, and a shader the driver will not compile.
     * Neither changes between one bind and the next, and retrying would pay the start-up timeout
     * on the main thread again on every rotation.</p>
     */
    private boolean mGlUnavailable;

    /**
     * The bound camera's calibration and zoom, for a renderer to project with. CameraX owns the
     * requests, so the zoom is read back from its zoom state rather than from a request.
     */
    private final LensOptics.Geometry mLensGeometry = new LensOptics.Geometry();

    /** Whether the bound configuration can take a still while it records. */
    private boolean mSnapshotWhileRecording;

    /**
     * Pairs each RAW frame CameraX hands over with the camera2 result that describes it, which
     * arrives separately through interop. Kept across binds, and cleared whenever one ends.
     */
    private final RawCapturePairer<TotalCaptureResult> mRawPairer =
            new RawCapturePairer<>(MAX_PENDING_RAW);

    /** The RAW capture whose images are still arriving, or null. Main thread only. */
    @Nullable private RawCapture mRawCapture;

    /**
     * Hands still-capture results to {@link #mRawPairer}, on the camera's own thread.
     *
     * <p>Every request the session issues reports here, preview frames included, and only a still
     * can be the other half of a DNG. Letting the rest in would push the still's result out of the
     * pairer before its frame arrived.</p>
     */
    private final CameraCaptureSession.CaptureCallback mRawCaptureCallback =
            new CameraCaptureSession.CaptureCallback() {
                @WorkerThread
                @Override public void onCaptureCompleted(
                        @NonNull CameraCaptureSession session,
                        @NonNull CaptureRequest request,
                        @NonNull TotalCaptureResult result) {
                    Integer intent = request.get(CaptureRequest.CONTROL_CAPTURE_INTENT);
                    Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
                    if (intent == null || timestamp == null
                            || intent != CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE) {
                        return;
                    }
                    RawCapturePairer.Pairing<TotalCaptureResult> pairing =
                            mRawPairer.offerMetadata(result, timestamp);
                    if (pairing != null) {
                        mMainHandler.post(() -> writeDng(pairing));
                    }
                }
            };

    /**
     * The burst pictures asked for whose capture result has not come back yet, in the order they
     * were asked for, which is the order the camera answers them in. Guarded by itself.
     */
    private final ArrayDeque<File> mBurstPicturesAwaitingResults = new ArrayDeque<>();

    /**
     * Hears each still the camera captures: tells the module how a burst picture was exposed,
     * so its motion can be picked out, and hands a RAW still's metadata to its DNG.
     */
    private final class StillCaptureCallback extends CameraCaptureSession.CaptureCallback {
        /** Whether the stills are RAW, whose metadata their DNG waits for. */
        private final boolean mRaw;

        StillCaptureCallback(boolean raw) {
            mRaw = raw;
        }

        @WorkerThread
        @Override public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
            onStillCaptured(request, result);
            if (mRaw) {
                mRawCaptureCallback.onCaptureCompleted(session, request, result);
            }
        }

        @WorkerThread
        @Override public void onCaptureFailed(@NonNull CameraCaptureSession session,
                @NonNull CaptureRequest request, @NonNull CaptureFailure failure) {
            onStillFailed(request);
        }
    }

    /** Notes that a burst picture was asked for, whose capture result comes back in turn. */
    @AnyThread
    void awaitBurstPictureResult(@NonNull File file) {
        synchronized (mBurstPicturesAwaitingResults) {
            mBurstPicturesAwaitingResults.add(file);
        }
    }

    /**
     * Hears a capture result: a still's tells the module how the oldest burst picture waiting on
     * one was exposed.
     */
    @AnyThread
    void onStillCaptured(@NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
        if (!isStill(request)) {
            return;
        }
        File burstPicture = nextBurstPictureAwaitingResult();
        Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
        Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        if (burstPicture != null && timestamp != null && exposure != null) {
            Long skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            onPictureExposed(burstPicture, timestamp, exposure, skew == null ? 0 : skew);
        }
    }

    /** Hears a failed capture: a still's picture fails too, and no result will come for it. */
    @AnyThread
    void onStillFailed(@NonNull CaptureRequest request) {
        if (isStill(request)) {
            nextBurstPictureAwaitingResult();
        }
    }

    /** Whether a request is for a still, taken fresh or from the frames the camera kept. */
    private static boolean isStill(@NonNull CaptureRequest request) {
        Integer intent = request.get(CaptureRequest.CONTROL_CAPTURE_INTENT);
        return intent != null && (intent == CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
                || intent == CaptureRequest.CONTROL_CAPTURE_INTENT_ZERO_SHUTTER_LAG);
    }

    /** The oldest burst picture still waiting on its capture result, taken off the queue. */
    @AnyThread
    @Nullable
    private File nextBurstPictureAwaitingResult() {
        synchronized (mBurstPicturesAwaitingResults) {
            return mBurstPicturesAwaitingResults.poll();
        }
    }

    /** Whether the caller asked for faces, which the bound request has to carry.
     *
     * <p>CameraX has no face detection of its own, so this is a camera2 request option and
     * session callback added through interop, both of which are fixed at bind time.</p> */
    private boolean mFaceDetectionRequested;

    /** How many faces the last report had, so an empty camera is not reported every frame. */
    private int mLastFaceCount;
    /** Resolution of the SurfaceTexture buffer for the latest display Preview request. */
    @Nullable private Size mPreviewResolution;
    /** Main-thread state of this CameraX backend. */
    private State mState = State.CLOSED;
    /** Whether the CameraView is attached to a window. */
    private boolean mViewAttached;
    /** Whether the optional view-tree lifecycle owner is at least STARTED. */
    private boolean mHostStarted;
    /** Last critical CameraState error already reported, preventing duplicate callbacks. */
    @Nullable private Integer mLastCriticalCameraError;
    /** Whether a critical runtime camera failure requires an explicit reopen. */
    private boolean mCriticalCameraFailure;
    /**
     * Whether this open has bound again for a display surface that reached CameraX too late,
     * which it does once, so a main thread held up at every bind can't bind it over and over.
     * Main thread.
     */
    private boolean mReboundForLateSurface;
    /**
     * Lens requested while recording, as a CameraSelector lens facing, applied after CameraX emits
     * Finalize.
     */
    @Nullable private Integer mPendingLensFacing;
    /** Whether the host is gone, after which the lifecycle registry cannot be driven again. */
    private boolean mDestroyed;
    /** Whether CameraView currently wants this backend open. */
    private boolean mOpenRequested;
    /** Whether confirmation UI has intentionally paused CameraX use cases. */
    private boolean mPaused;
    /** Requested lens, as a CameraSelector lens facing: back, front or external. */
    private int mLensFacing = CameraSelector.LENS_FACING_BACK;
    /**
     * Whether {@link #mLensFacing} is the front camera, whose frames are mirrored. Changed only
     * alongside it.
     */
    private boolean mFrontFacing;
    /** Sensor orientation for the requested lens, available before CameraX finishes binding. */
    private int mSensorOrientation;
    /**
     * The zoom asked for, held to the bound camera's range, which is what getZoomRatio reports.
     * Applied again on every bind and whenever the camera opens, since CameraX starts both at 1x
     * and turns away a request made before the camera is running.
     */
    private float mZoomRatio = 1f;
    /** The last zoom the camera confirmed, which a request it fails goes back to. */
    private float mConfirmedZoomRatio = 1f;
    /** The camera, and the range, {@link #mZoomPresets} was worked out for. */
    @Nullable private String mZoomPresetsKey;
    /** The bound camera's zoom presets, kept because each lens they come from costs a lookup. */
    @NonNull private float[] mZoomPresets = {1f};
    /**
     * The exposure index last asked for, which ICameraModule's is not: that one is what the camera
     * confirmed. Applied again after every bind. Main thread only.
     */
    private int mRequestedExposureCompensation;
    /**
     * Last non-zero CameraView layout width used to choose resolutions and ViewPort: the one the
     * use cases were last bound for, or the last that settled.
     */
    private int mLastWidth;
    /**
     * Last non-zero CameraView layout height used to choose resolutions and ViewPort: the one the
     * use cases were last bound for, or the last that settled.
     */
    private int mLastHeight;
    /** Set when a layout settles during a capture, so the rebind it asks for is owed, not lost. */
    private boolean mSizeRebindPending;
    /**
     * Set while a new aspect ratio waits for a resize to settle, which binds it; any bind clears
     * it. Main thread only.
     */
    private boolean mRatioPending;
    /** Binds a waiting ratio when the layout it waited for left the view's bounds as they were. */
    private final Runnable mRatioFallback = () -> {
        if (mRatioPending) onLayoutSettled();
    };
    /** Monotonic token invalidating stale provider, surface, and binding callbacks. */
    private long mGeneration;
    /**
     * The bind, by its {@link #mGeneration}, whose camera has begun capturing for its display
     * preview, or -1 before one has. Until the latest bind's has, the frames reaching the view are
     * the last camera's: a bind leaves the camera it replaces streaming into the same texture until
     * that camera closes. Main thread.
     */
    private long mStreamingGeneration = -1;
    /** Monotonic token ensuring an image request reports at most one terminal result. */
    private long mImageOperationId;
    /** Monotonic token ensuring a video request reports at most one terminal result. */
    private long mVideoOperationId;
    /** Usable media duration reported by CameraX for the active recording. */
    private long mRecordedVideoDurationMillis;
    /** Pending image destination while a terminal callback is outstanding. */
    @Nullable private File mPendingImageFile;

    /** Whether the shutter has fired for the picture {@link #mPendingImageFile} is for. */
    private boolean mPendingImageExposed;

    /**
     * Whether a close is waiting for a picture past its shutter before it lets the camera go. See
     * {@link ICameraModule#close}.
     */
    private boolean mClosingAfterPicture;
    /** The burst being taken, or null. Rebinding waits for it, as it does for a picture. */
    @Nullable private Burst mBurst;
    /**
     * Whether the bound camera has had time to settle, so that a hold keeps a settled exposure
     * rather than a camera's first guess. Main thread.
     */
    private boolean mSettled;
    /** Applies the holds once the bound camera has had time to settle. */
    private final Runnable mSettleRunnable = () -> {
        mSettled = true;
        applyRequestOptionsOnMainThread();
    };
    /**
     * Which lens has had its moment to settle since the camera opened, or null for none. A rebind
     * of that lens keeps what it settled on.
     */
    @Nullable private Boolean mSettledFrontFacing;
    /**
     * The metering area of the point last focused on, in {@link CameraView#focus}'s coordinates,
     * where a spot meters, or null for none. Main thread.
     */
    @Nullable private Rect mFocusedArea;
    /** The focus area of the point last focused on, where a held focus holds, or null. */
    @Nullable private Rect mFocusedFocusArea;
    /** Whether a focus-and-metering action of the holds' or the metering's is standing. */
    private boolean mStandingAction;
    /** Whether the standing action holds the focus. */
    private boolean mFocusHoldApplied;
    /** The exposure areas the standing action meters, or null before one. */
    @Nullable private List<MeteringAreas.Area> mAppliedAreas;
    /** Stands the app's metering again once a tap's own action has cancelled itself. */
    private final Runnable mReapplyMetering = () -> {
        mStandingAction = false;
        mAppliedAreas = null;
        applyStandingActionOnMainThread();
    };
    /** Pending maximum-duration stop task for the active recording. */
    @Nullable private Runnable mDurationStopTask;
    /** Pending still-image timeout task. */
    @Nullable private Runnable mImageTimeoutTask;
    /** Pending recording-start timeout task. */
    @Nullable private Runnable mRecordingStartTimeoutTask;
    /**
     * Pending recording-finalize timeout task: the one that lets go of the recording, then the one
     * that abandons it.
     */
    @Nullable private Runnable mRecordingFinalizeTimeoutTask;
    /** Snapshot of requested lens facing guarded by mSnapshotLock. */
    private boolean mSnapshotFrontFacing;
    /** Snapshot of {@link #mLensFacing} guarded by mSnapshotLock. */
    private int mSnapshotLensFacing = CameraSelector.LENS_FACING_BACK;
    /** Snapshot of pause state guarded by mSnapshotLock. */
    private boolean mSnapshotPaused;
    /** Snapshot of recording state guarded by mSnapshotLock. */
    private boolean mSnapshotRecording;
    /** Snapshot of whether the recording is paused guarded by mSnapshotLock. */
    private boolean mSnapshotRecordingPaused;
    /** Snapshot of the zoom ratio guarded by mSnapshotLock. */
    private float mSnapshotZoomRatio = 1f;
    /** Snapshot of the bound camera's minimum zoom ratio guarded by mSnapshotLock. */
    private float mSnapshotMinZoomRatio = 1f;
    /** Snapshot of the bound camera's maximum zoom ratio guarded by mSnapshotLock. */
    private float mSnapshotMaxZoomRatio = 1f;
    /** Snapshot of the bound camera's zoom presets guarded by mSnapshotLock. */
    @NonNull private float[] mSnapshotZoomPresets = {1f};
    /**
     * The physical camera the bind under way draws its streams from, or null for the camera as a
     * whole. Main thread only.
     */
    @Nullable private String mBindingLensId;
    /** Snapshot of the bound camera's physical lenses guarded by mSnapshotLock. */
    @NonNull private List<CameraLens> mSnapshotLenses = Collections.emptyList();
    /** Guards {@link #mLensesCameraId} and {@link #mLenses}. */
    private final Object mLensLock = new Object();
    /** The camera {@link #mLenses} were read from, or null before any were. */
    @Nullable private String mLensesCameraId;
    /** The physical lenses behind {@link #mLensesCameraId}, read once per camera. */
    @NonNull private List<CameraLens> mLenses = Collections.emptyList();
    /** Snapshot of front-camera availability guarded by mSnapshotLock. */
    private boolean mSnapshotHasFrontCamera;
    /**
     * Whether CameraX had started when the snapshot was taken, guarded by mSnapshotLock. Until it
     * has, which cameras there are is asked of the camera service instead.
     */
    private boolean mSnapshotProviderReady;
    /** Snapshot of flash availability guarded by mSnapshotLock. */
    private boolean mSnapshotHasFlash;
    /** Snapshot of HDR capture availability guarded by mSnapshotLock. */
    private boolean mSnapshotHdrSupported;
    /** Snapshot of preview stabilization availability guarded by mSnapshotLock. */
    private boolean mSnapshotPreviewStabilizationSupported;
    /** Snapshot of video stabilization availability guarded by mSnapshotLock. */
    private boolean mSnapshotVideoStabilizationSupported;
    /** Snapshot of optical stabilization availability guarded by mSnapshotLock. */
    private boolean mSnapshotOpticalStabilizationSupported;
    /** Snapshot of the noise reduction levels on offer guarded by mSnapshotLock. */
    private Set<CameraView.ProcessingLevel> mSnapshotNoiseReductions =
            EnumSet.of(CameraView.ProcessingLevel.AUTO);
    /** Snapshot of the sharpening levels on offer guarded by mSnapshotLock. */
    private Set<CameraView.ProcessingLevel> mSnapshotSharpenings =
            EnumSet.of(CameraView.ProcessingLevel.AUTO);
    /** Snapshot of exposure-control availability guarded by mSnapshotLock. */
    private boolean mSnapshotExposureSupported;
    /** Snapshot of minimum exposure compensation guarded by mSnapshotLock. */
    private int mSnapshotMinExposure;
    /** Snapshot of maximum exposure compensation guarded by mSnapshotLock. */
    private int mSnapshotMaxExposure;
    /** Snapshot of the EV one exposure compensation index is worth guarded by mSnapshotLock. */
    private float mSnapshotExposureStep;
    /** Snapshot of low-light boost availability guarded by mSnapshotLock. */
    private boolean mSnapshotLowLightBoostSupported;
    /** Snapshot of whether the bound camera writes Display P3 pictures guarded by mSnapshotLock. */
    private boolean mSnapshotDisplayP3Supported;
    /**
     * Snapshot of the photo modes the active lens runs through the phone maker's processing,
     * guarded by mSnapshotLock.
     */
    private Set<Integer> mSnapshotPhotoModes = Collections.emptySet();
    /**
     * Snapshot of whether the active lens's own HDR writes Ultra HDR pictures, guarded by
     * mSnapshotLock.
     */
    private boolean mSnapshotOwnHdrWritesUltraHdr;

    public CameraXModule(CameraView cameraView) {
        super(cameraView);
        mMainExecutor = ContextCompat.getMainExecutor(getContext());
        mLifecycleRegistry.setCurrentState(Lifecycle.State.CREATED);
        mViewAttached = getView().isAttachedToWindow();
        getView().addOnAttachStateChangeListener(mAttachStateListener);
        mHostActivity = findActivity(getContext());
        if (mHostActivity != null) {
            mHostActivity.getApplication()
                    .registerActivityLifecycleCallbacks(mActivityLifecycleCallbacks);
        }
        updateHostLifecycleOwner();
        mCharacteristics = new CameraCharacteristicsCache(getContext());
        // The snapshot and the bind read them on the main thread, which mustn't wait on the
        // camera service: a busy or paused HAL holds the call for seconds.
        CHARACTERISTICS_EXECUTOR.execute(() -> {
            try {
                mCharacteristics.fetchAll();
            } finally {
                // The provider waits for this, so it comes whatever the fetch ran into.
                mMainExecutor.execute(this::onCharacteristicsFetched);
            }
        });
        mCameraProviderFuture = ProcessCameraProvider.getInstance(getContext());
        mCameraProviderFuture.addListener(this::onProviderReady, mMainExecutor);
    }

    /** Lets the provider go on, if it was waiting for the characteristics. */
    @MainThread
    private void onCharacteristicsFetched() {
        mCharacteristicsFetched = true;
        if (mProviderAwaitsCharacteristics) {
            mProviderAwaitsCharacteristics = false;
            onProviderReady();
        }
    }

    @NonNull @Override public Lifecycle getLifecycle() { return mLifecycleRegistry; }

    private void publishSnapshot() {
        boolean hasFrontCamera = false;
        Set<Integer> photoModes = new HashSet<>();
        boolean ownHdrWritesUltraHdr = false;
        ProcessCameraProvider provider = mCameraProvider;
        if (provider != null) {
            try {
                hasFrontCamera = provider.hasCamera(selectorFor(CameraSelector.LENS_FACING_FRONT));
                ExtensionsManager extensionsManager = mExtensionsManager;
                if (extensionsManager != null) {
                    CameraSelector selector = selectorFor(mLensFacing);
                    for (int photoMode : OWN_PHOTO_MODES) {
                        if (extensionsManager.isExtensionAvailable(
                                selector, toExtensionMode(photoMode))) {
                            photoModes.add(photoMode);
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 34
                            && photoModes.contains(CameraView.PhotoMode.HDR)) {
                        ownHdrWritesUltraHdr = writesUltraHdr(provider.getCameraInfo(
                                extensionsManager.getExtensionEnabledCameraSelector(
                                        selector, ExtensionMode.HDR)));
                    }
                }
            } catch (CameraInfoUnavailableException | RuntimeException error) {
                Log.w(TAG, "Unable to refresh CameraX capabilities", error);
            }
        }
        Camera camera = mActiveCamera;
        CameraInfo cameraInfo = camera == null ? null : camera.getCameraInfo();
        boolean hasFlash = cameraInfo != null && cameraInfo.hasFlashUnit();
        float minZoomRatio = 1f;
        float maxZoomRatio = 1f;
        float[] zoomPresets = {1f};
        List<CameraLens> lenses = Collections.emptyList();
        boolean hdrSupported = false;
        boolean previewStabilizationSupported = false;
        boolean videoStabilizationSupported = false;
        boolean opticalStabilizationSupported = false;
        Set<CameraView.ProcessingLevel> noiseReductions = EnumSet.of(CameraView.ProcessingLevel.AUTO);
        Set<CameraView.ProcessingLevel> sharpenings = EnumSet.of(CameraView.ProcessingLevel.AUTO);
        boolean exposureSupported = false;
        int minExposure = 0;
        int maxExposure = 0;
        float exposureStep = 0f;
        boolean lowLightBoostSupported = false;
        boolean displayP3Supported = false;
        if (cameraInfo != null) {
            // Each of these asks the camera a separate question, and a camera that cannot answer
            // one throws rather than declining: Recorder.getVideoCapabilities, for instance,
            // fails outright on a camera with no encoder profiles. This runs from lifecycle
            // callbacks and from CameraX's own listeners, so an escaping exception takes the host
            // down. Ask each question on its own and treat a failure as unsupported, which is
            // what an unanswerable capability means anyway.
            float[] zoom = query(cameraInfo, "zoom", CameraInfoAnswers::zoomRange, null);
            if (zoom != null && zoom[1] > zoom[0]) {
                minZoomRatio = zoom[0];
                maxZoomRatio = zoom[1];
            }
            float min = minZoomRatio;
            float max = maxZoomRatio;
            zoomPresets = query(cameraInfo, "zoom presets",
                    info -> zoomPresets(info, min, max), zoomPresets);
            lenses = query(cameraInfo, "lenses", this::lensesOf, lenses);
            CameraLens lens = getLens();
            if (lens != null && lenses.contains(lens)) {
                // Held at the lens picked, which the camera would otherwise leave as it zooms.
                minZoomRatio = lens.getZoomRatio();
                maxZoomRatio = lens.getZoomRatio();
                zoomPresets = new float[] {lens.getZoomRatio()};
                mZoomRatio = lens.getZoomRatio();
            }
            hdrSupported = query(cameraInfo, "HDR", CameraXModule::supportsHdr, false);
            previewStabilizationSupported = query(cameraInfo, "preview stabilization",
                    info -> CameraInfoAnswers.previewCapabilities(info)
                            .isStabilizationSupported(), false);
            videoStabilizationSupported = query(cameraInfo, "video stabilization",
                    info -> CameraInfoAnswers.videoCapabilities(info)
                            .isStabilizationSupported(), false);
            CameraCharacteristics characteristics = cameraCharacteristics(cameraInfo);
            if (characteristics != null) {
                opticalStabilizationSupported =
                        Camera2Module.offersOpticalStabilization(characteristics);
                noiseReductions = Camera2Module.processingLevels(characteristics.get(
                        CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES));
                sharpenings = Camera2Module.processingLevels(
                        characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES));
            }
            exposureSupported = query(cameraInfo, "exposure",
                    info -> info.getExposureState().isExposureCompensationSupported(), false);
            // A camera that cannot compensate reports no range, whatever it publishes, so that a
            // control sized by it offers nothing the camera refuses.
            if (exposureSupported) {
                minExposure = query(cameraInfo, "minimum exposure",
                        info -> info.getExposureState().getExposureCompensationRange().getLower(),
                        0);
                maxExposure = query(cameraInfo, "maximum exposure",
                        info -> info.getExposureState().getExposureCompensationRange().getUpper(),
                        0);
                exposureStep = query(cameraInfo, "exposure step",
                        info -> info.getExposureState().getExposureCompensationStep().floatValue(),
                        0f);
            }
            lowLightBoostSupported = query(cameraInfo, "low-light boost",
                    CameraInfo::isLowLightBoostSupported, false);
            displayP3Supported = query(cameraInfo, "colour spaces", info -> listsColorSpace(
                    info, CameraView.ColorSpace.DISPLAY_P3, ImageFormat.JPEG), false);
        }
        synchronized (mSnapshotLock) {
            mSnapshotFrontFacing = mFrontFacing;
            mSnapshotLensFacing = mLensFacing;
            mSnapshotPaused = mPaused;
            mSnapshotRecording = isRecordingUnderWay();
            mSnapshotRecordingPaused = isRecordingUnderWay() && mRecordingPaused;
            mSnapshotZoomRatio = mZoomRatio;
            mSnapshotMinZoomRatio = minZoomRatio;
            mSnapshotMaxZoomRatio = maxZoomRatio;
            mSnapshotZoomPresets = zoomPresets;
            mSnapshotLenses = lenses;
            mSnapshotHasFrontCamera = hasFrontCamera;
            mSnapshotProviderReady = provider != null;
            mSnapshotHasFlash = hasFlash;
            mSnapshotHdrSupported = hdrSupported;
            mSnapshotPreviewStabilizationSupported = previewStabilizationSupported;
            mSnapshotVideoStabilizationSupported = videoStabilizationSupported;
            mSnapshotOpticalStabilizationSupported = opticalStabilizationSupported;
            mSnapshotNoiseReductions = noiseReductions;
            mSnapshotSharpenings = sharpenings;
            mSnapshotExposureSupported = exposureSupported;
            mSnapshotMinExposure = minExposure;
            mSnapshotMaxExposure = maxExposure;
            mSnapshotExposureStep = exposureStep;
            mSnapshotLowLightBoostSupported = lowLightBoostSupported;
            mSnapshotDisplayP3Supported = displayP3Supported;
            mSnapshotPhotoModes = Collections.unmodifiableSet(photoModes);
            mSnapshotOwnHdrWritesUltraHdr = ownHdrWritesUltraHdr;
        }
    }

    /** One capability question, with its own failure handled. */
    private interface CapabilityQuery<T> {
        T ask(@NonNull CameraInfo cameraInfo);
    }

    /**
     * Asks the camera one question, answering with {@code fallback} when it cannot say.
     *
     * <p>A capability query that throws is reported as unsupported rather than propagated,
     * because this is called from lifecycle and CameraX callbacks where nothing can handle it.</p>
     */
    private static <T> T query(@NonNull CameraInfo cameraInfo, @NonNull String name,
            @NonNull CapabilityQuery<T> capabilityQuery, T fallback) {
        try {
            return capabilityQuery.ask(cameraInfo);
        } catch (RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report " + name, error);
            return fallback;
        }
    }

    private void onHostAttachmentChanged(boolean attached) {
        mViewAttached = attached;
        updateHostLifecycleOwner();
        updateBackendLifecycle();
    }

    private void updateHostLifecycleOwner() {
        LifecycleOwner owner = ViewTreeLifecycleOwner.get(getView());
        if (owner == mHostLifecycleOwner) {
            mHostStarted = (mHostActivity == null || mHostActivityStarted)
                    && (owner == null || owner.getLifecycle().getCurrentState()
                    .isAtLeast(Lifecycle.State.STARTED));
            return;
        }
        if (mHostLifecycleOwner != null) {
            mHostLifecycleOwner.getLifecycle().removeObserver(mHostLifecycleObserver);
        }
        mHostLifecycleOwner = owner;
        if (owner == null) {
            mHostStarted = mHostActivity == null || mHostActivityStarted;
        } else {
            owner.getLifecycle().addObserver(mHostLifecycleObserver);
            mHostStarted = (mHostActivity == null || mHostActivityStarted)
                    && owner.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED);
        }
    }

    private void onHostLifecycleChanged(@NonNull LifecycleOwner owner) {
        if (owner != mHostLifecycleOwner) return;
        if (owner.getLifecycle().getCurrentState() == Lifecycle.State.DESTROYED) {
            closeOnMainThread();
            destroyOnMainThread();
            return;
        }
        mHostStarted = (mHostActivity == null || mHostActivityStarted)
                && owner.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED);
        updateBackendLifecycle();
    }

    /**
     * Retires this backend once its host is gone.
     *
     * <p>ProcessCameraProvider observes the lifecycle this module owns, and the module observes
     * the host's, so leaving the registry short of DESTROYED kept both sides registered after the
     * host went away. The registry is one-way, so everything that would drive it afterwards has
     * to stop as well.</p>
     */
    private void destroyOnMainThread() {
        if (mDestroyed) return;
        mDestroyed = true;
        // Nothing hands the camera on from a module that's gone.
        mWhenCameraSettled.clear();
        mCameraUnsettled = false;
        mMainHandler.removeCallbacks(mCameraSettleDeadline);

        if (mHostLifecycleOwner != null) {
            mHostLifecycleOwner.getLifecycle().removeObserver(mHostLifecycleObserver);
            mHostLifecycleOwner = null;
        }
        getView().removeOnAttachStateChangeListener(mAttachStateListener);
        releaseRecordingStreams();
        releaseRecordingHost();
        releaseCopyHost();
        releaseFrameEffect();
        mLifecycleRegistry.setCurrentState(Lifecycle.State.DESTROYED);
        mState = State.CLOSED;
    }

    /**
     * Moves this module's lifecycle, unless it is destroyed. A recording the host's end stopped
     * still reports afterwards, and the registry throws rather than leave DESTROYED.
     */
    @MainThread
    private void moveLifecycleTo(@NonNull Lifecycle.State state) {
        if (mDestroyed) return;
        mLifecycleRegistry.setCurrentState(state);
    }

    private void onHostActivityStartedChanged(@NonNull Activity activity, boolean started) {

        if (activity != mHostActivity) return;
        mHostActivityStarted = started;
        mHostStarted = started && (mHostLifecycleOwner == null
                || mHostLifecycleOwner.getLifecycle().getCurrentState()
                .isAtLeast(Lifecycle.State.STARTED));
        updateBackendLifecycle();
    }

    @Nullable private static Activity findActivity(@NonNull Context initialContext) {
        Context context = initialContext;
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) return (Activity) context;
            Context baseContext = ((ContextWrapper) context).getBaseContext();
            if (baseContext == context) break;
            context = baseContext;
        }
        return context instanceof Activity ? (Activity) context : null;
    }

    private boolean isHostActive() {
        boolean hasLifecycleHost = mHostLifecycleOwner != null || mHostActivity != null;
        return mViewAttached && (!hasLifecycleHost || mHostStarted);
    }

    @SuppressLint("MissingPermission")
    private void updateBackendLifecycle() {
        if (mDestroyed) return;
        if (mPendingImageFile != null && mPendingImageExposed) {
            // CameraX aborts a capture whose lifecycle stops or whose use cases are unbound, so a
            // host stopping under a picture past its shutter waits for the picture, as a close
            // does. onPictureSettled catches the lifecycle up.
            return;
        }
        if (!mOpenRequested) {
            moveLifecycleTo(Lifecycle.State.CREATED);
            return;
        }
        if (isHostActive()) {
            moveLifecycleTo(Lifecycle.State.STARTED);
            if (mCameraProvider != null && !isRecordingUnderWay()
                    && mBoundUseCases.isEmpty() && !mPaused) {
                reconcileUseCases(true);
            }
            return;
        }
        if (isRecordingUnderWay()) {
            stopRecordingOnMainThread();
            return;
        }
        unbindCurrentUseCases();
        moveLifecycleTo(Lifecycle.State.CREATED);
        mState = State.SUSPENDED;
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override public void open() { runOnMainThread(this::openOnMainThread); }

    @SuppressLint("MissingPermission")
    private void openOnMainThread() {
        if (mDestroyed) return;
        if (mOpenRequested && mState != State.ERROR) return;
        FaceTracker faces = mFaceTracker;
        if (faces != null && mFrameAnalyzer == null) {
            // Closing let the face analyzer go; it binds with the rest as the camera opens.
            startFrameAnalyzerOnMainThread(new CameraXFaceAnalyzer(faces), "Face");
        }
        mOpenRequested = true;
        mPaused = false;
        mLastCriticalCameraError = null;
        mCriticalCameraFailure = false;
        mReboundForLateSurface = false;
        mPendingLensFacing = null;
        mGeneration++;
        updateBackendLifecycle();
        publishSnapshot();
    }

    @Override public void close() {
        runOnMainThread(() -> {
            // The next open settles again, whatever lens it is.
            mSettledFrontFacing = null;
            mSettled = false;
            mMainHandler.removeCallbacks(mSettleRunnable);
            closeOnMainThread();
        });
    }

    private void closeOnMainThread() {
        if (mDestroyed) return;
        if (!mOpenRequested && mState == State.CLOSED) return;
        mOpenRequested = false;
        mPaused = false;
        mPendingLensFacing = null;
        mGeneration++;
        if (mPendingImageFile != null && mPendingImageExposed) {
            // Past its shutter, the picture is finished: unbinding now would abort it, so the
            // camera stays bound until it is in, or given up on.
            mClosingAfterPicture = true;
            scheduleImageTimeout(mImageOperationId, FINISH_PICTURE_TIMEOUT_MILLIS);
        } else {
            failPendingImage(new CameraError.Cancelled(
                    "The camera closed before the picture was taken"));
        }
        if (mBurst != null) mBurst.end();
        cancelRecordingTimeouts();
        cancelDurationStop();
        publishSnapshot();
        if (isRecordingUnderWay()) {
            stopRecordingOnMainThread();
            return;
        }
        if (mClosingAfterPicture) {
            return;
        }
        releaseAllUseCases();
        moveLifecycleTo(Lifecycle.State.CREATED);
        mState = State.CLOSED;
        publishSnapshot();
    }

    private void onProviderReady() {
        if (!mCharacteristicsFetched) {
            // What it does next reads them: it goes on once they're in.
            mProviderAwaitsCharacteristics = true;
            return;
        }
        try {
            mCameraProvider = mCameraProviderFuture.get();
            fallBackToALensThereIs(mCameraProvider);
            initializeExtensions();
            publishSnapshot();
            getContext().sendBroadcast(new Intent(CameraView.ACTION_CAMERA_STATE_CHANGED)
                    .setPackage(getContext().getPackageName()));
            if (mOpenRequested) updateBackendLifecycle();
        } catch (ExecutionException e) {
            failProvider(e.getCause() == null ? e : e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failProvider(e);
        } catch (RuntimeException e) {
            failProvider(e);
        }
    }

    private void initializeExtensions() {
        if (mExtensionsRequested || mCameraProvider == null) return;
        mExtensionsRequested = true;
        Context context = getContext();
        ProcessCameraProvider provider = mCameraProvider;
        // Asked for off the main thread: before the future returns, CameraX asks the camera
        // service, on the calling thread, which photo modes each camera has.
        CHARACTERISTICS_EXECUTOR.execute(() -> {
            ListenableFuture<ExtensionsManager> future;
            try {
                future = ExtensionsManager.getInstanceAsync(context, provider);
            } catch (RuntimeException error) {
                Log.w(TAG, "The phone maker's photo modes are unavailable", error);
                return;
            }
            future.addListener(() -> {
                askForPhotoModes(future);
                mMainExecutor.execute(() -> onExtensionsManagerReady(future));
            }, CHARACTERISTICS_EXECUTOR);
        });
    }

    /**
     * Asks which photo modes each lens has, as publishSnapshot does, so CameraX reads each
     * camera's extension characteristics here and keeps them. Starting up, CameraX stops reading
     * at the first camera that has a mode, and publishSnapshot runs on the main thread, where a
     * camera it hadn't read yet costs a call to the camera service.
     */
    @WorkerThread
    private static void askForPhotoModes(@NonNull ListenableFuture<ExtensionsManager> future) {
        ExtensionsManager extensionsManager;
        try {
            extensionsManager = future.get();
        } catch (ExecutionException | RuntimeException error) {
            // onExtensionsManagerReady reports it.
            return;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return;
        }
        for (int lensFacing : new int[] {
                CameraSelector.LENS_FACING_BACK, CameraSelector.LENS_FACING_FRONT}) {
            for (int photoMode : OWN_PHOTO_MODES) {
                try {
                    extensionsManager.isExtensionAvailable(
                            selectorFor(lensFacing), toExtensionMode(photoMode));
                } catch (RuntimeException error) {
                    if (DEBUG) Log.d(TAG, "Camera cannot list its photo modes", error);
                }
            }
        }
    }

    /** Puts the phone maker's photo modes to use, once CameraX has said which there are. */
    @MainThread
    private void onExtensionsManagerReady(@NonNull ListenableFuture<ExtensionsManager> future) {
        try {
            mExtensionsManager = future.get();
            publishSnapshot();
            // The camera may turn out to blur on its own, which takes over from the
            // library's blur, or to have the mode it was asked for, which a bind applies.
            applyFrameEffectForPhotoMode();
            // Only a photo mode the camera can now be bound with changes the bind. Binding
            // again for nothing would hand the camera back, for a moment, to a view beside
            // this one that it took the camera from.
            if (getPhotoMode() != CameraView.PhotoMode.NONE && mOpenRequested
                    && !isRecordingUnderWay() && !mPaused && isHostActive()) {
                reconcileUseCases(true);
            }
            applyBlurFallback();
        } catch (ExecutionException error) {
            Log.w(TAG, "The phone maker's photo modes are unavailable", error.getCause());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "Asking for the phone maker's photo modes was interrupted", error);
        }
    }

    private void failProvider(@NonNull Throwable error) {
        mState = State.ERROR;
        Log.e(TAG, "Unable to initialize CameraX", error);
        if (mOpenRequested) onCameraError(error);
    }

    @MainThread
    @Override
    public void whenCameraSettled(@NonNull Runnable then) {
        if (!mCameraUnsettled || mDestroyed) {
            then.run();
            return;
        }
        mWhenCameraSettled.add(then);
    }

    @MainThread
    @Override
    public void cancelWhenCameraSettled(@NonNull Runnable then) {
        mWhenCameraSettled.remove(then);
    }

    /**
     * Ends the wait for the bound camera's open, running what waited on it. Posted, since this
     * can be reached from inside a close, which what waited may close again.
     */
    @MainThread
    private void settleCamera() {
        mCameraUnsettled = false;
        mMainHandler.removeCallbacks(mCameraSettleDeadline);
        if (mWhenCameraSettled.isEmpty()) return;
        List<Runnable> waiting = new ArrayList<>(mWhenCameraSettled);
        mWhenCameraSettled.clear();
        for (Runnable then : waiting) {
            mMainHandler.post(then);
        }
    }

    @MainThread
    private void observeCameraState(@NonNull Camera camera) {
        if (mObservedCameraState != null && mCameraStateObserver != null) {
            mObservedCameraState.removeObserver(mCameraStateObserver);
        }
        cancelRecoveryDeadline();
        cancelBusyDeadline();
        long generation = mGeneration;
        LiveData<CameraState> source = camera.getCameraInfo().getCameraState();
        CameraState atBind = source.getValue();
        // A camera already open for earlier use cases has no open on its way for these.
        mCameraUnsettled = atBind == null || atBind.getType() != CameraState.Type.OPEN;
        mMainHandler.removeCallbacks(mCameraSettleDeadline);
        if (mCameraUnsettled) {
            mMainHandler.postDelayed(mCameraSettleDeadline, CAMERA_SETTLE_DEADLINE_MILLIS);
        } else {
            settleCamera();
        }
        CameraStateSinceBind sinceBind = new CameraStateSinceBind(atBind);
        CameraRecovery recovery = new CameraRecovery();
        Runnable recoveryDeadline = () -> {
            mRecoveryDeadline = null;
            if (generation != mGeneration || camera != mActiveCamera
                    || source != mObservedCameraState) {
                return;
            }
            CameraState.StateError error = recovery.giveUp();
            if (error == null) return;
            Log.w(TAG, "CameraX didn't open the camera again within "
                    + CameraRecovery.DEADLINE_MILLIS + " ms of camera error " + error.getCode());
            failOnCriticalError(error);
        };
        Runnable busyDeadline = () -> {
            CameraState.StateError error = mBusyError;
            mBusyDeadline = null;
            mBusyError = null;
            if (generation != mGeneration || camera != mActiveCamera
                    || source != mObservedCameraState || error == null) {
                return;
            }
            Log.w(TAG, "CameraX didn't open the camera within " + BusyCameraRetry.WINDOW_MILLIS
                    + " ms of camera error " + error.getCode());
            failBusyCamera(error);
        };
        Observer<CameraState> observer = cameraState -> {
            if (generation != mGeneration || camera != mActiveCamera
                    || source != mObservedCameraState) {
                return;
            }
            if (!sinceBind.isAboutTheBind(cameraState)) {
                if (cameraState.getError() != null) {
                    Log.d(TAG, "Ignoring camera error " + cameraState.getError().getCode()
                            + " left over from before the use cases were bound");
                }
                return;
            }
            if (cameraState.getType() == CameraState.Type.OPEN
                    || cameraState.getType() == CameraState.Type.CLOSED) {
                settleCamera();
            }
            onCameraStateChanged(cameraState, recovery, recoveryDeadline, busyDeadline);
        };
        mObservedCameraState = source;
        mCameraStateObserver = observer;
        source.observe(this, observer);
    }

    /**
     * Acts on a state of the observed camera.
     *
     * @param recovery the observed camera's recovery from a fatal error
     * @param recoveryDeadline what fails that recovery, posted as it starts
     * @param busyDeadline what fails the camera as busy, posted when it is first reported busy
     */
    @MainThread
    private void onCameraStateChanged(@NonNull CameraState cameraState,
            @NonNull CameraRecovery recovery, @NonNull Runnable recoveryDeadline,
            @NonNull Runnable busyDeadline) {
        CameraState.StateError error = cameraState.getError();
        switch (recovery.onStateChanged(cameraState)) {
            case CameraRecovery.STARTED:
                Log.w(TAG, "CameraX is opening the camera again after camera error "
                        + error.getCode(), error.getCause());
                cancelRecoveryDeadline();
                mRecoveryDeadline = recoveryDeadline;
                mMainHandler.postDelayed(recoveryDeadline, CameraRecovery.DEADLINE_MILLIS);
                return;
            case CameraRecovery.RECOVERED:
                Log.i(TAG, "CameraX opened the camera again");
                cancelRecoveryDeadline();
                break;
            case CameraRecovery.GAVE_UP:
                cancelRecoveryDeadline();
                CameraState.StateError started = recovery.giveUp();
                if (started != null) failOnCriticalError(started);
                return;
            case CameraRecovery.NONE:
            default:
                break;
        }
        if (error == null) {
            mLastCriticalCameraError = null;
            if (cameraState.getType() == CameraState.Type.OPEN) {
                cancelBusyDeadline();
                // The first moment the camera takes a zoom, so one asked for while it was opening
                // is asked for again.
                applyZoomOnMainThread();
            }
            return;
        }
        if (isBusy(error)) {
            onCameraBusy(error, busyDeadline);
            return;
        }
        if (error.getType() == CameraState.ErrorType.RECOVERABLE) {
            Log.w(TAG, "CameraX is recovering from camera error " + error.getCode(),
                    error.getCause());
            return;
        }
        // CameraX reports the error again as it closes the camera to open it, and again for each
        // open that fails while the recovery is under way.
        if (recovery.isRecovering()
                && error.getCode() == CameraState.ERROR_CAMERA_FATAL_ERROR) {
            return;
        }
        cancelRecoveryDeadline();
        recovery.giveUp();
        failOnCriticalError(error);
    }

    /** Takes back the observed camera's recovery deadline, if one is posted. */
    @MainThread
    private void cancelRecoveryDeadline() {
        Runnable deadline = mRecoveryDeadline;
        mRecoveryDeadline = null;
        if (deadline != null) mMainHandler.removeCallbacks(deadline);
    }

    /** Whether an error says another client holds the camera, or too many cameras are open. */
    @AnyThread
    static boolean isBusy(@NonNull CameraState.StateError error) {
        return error.getCode() == CameraState.ERROR_CAMERA_IN_USE
                || error.getCode() == CameraState.ERROR_MAX_CAMERAS_IN_USE;
    }

    /**
     * Starts the busy window on the first report that another client holds the camera.
     *
     * <p>CameraX counts a busy camera as an error it recovers from, and waits for it with no end,
     * opening it the moment the other client lets it go. A camera changing hands, as it does when
     * the user switches apps, opens within the window, and nothing is reported. One held for
     * longer fails when the window runs out, so the app is told what Camera2 and the old API tell
     * it.</p>
     *
     * @param busyDeadline what fails the camera, posted unless the window has already started
     */
    @MainThread
    private void onCameraBusy(@NonNull CameraState.StateError error,
            @NonNull Runnable busyDeadline) {
        mBusyError = error;
        if (mBusyDeadline != null) return;
        Log.w(TAG, "CameraX is waiting for a camera another client holds, camera error "
                + error.getCode(), error.getCause());
        mBusyDeadline = busyDeadline;
        mMainHandler.postDelayed(busyDeadline, BusyCameraRetry.WINDOW_MILLIS);
    }

    /** Takes back the observed camera's busy deadline, if one is posted. */
    @MainThread
    private void cancelBusyDeadline() {
        Runnable deadline = mBusyDeadline;
        mBusyDeadline = null;
        mBusyError = null;
        if (deadline != null) mMainHandler.removeCallbacks(deadline);
    }

    /**
     * Fails a camera another client has held for the whole busy window: closes it, which also
     * stops CameraX waiting for it, and reports it busy. A failed view's camera has stopped, as it
     * has on the other backends, and stays stopped until the view is opened again; left waiting,
     * CameraX would open the camera behind a view that says it failed.
     */
    @MainThread
    private void failBusyCamera(@NonNull CameraState.StateError error) {
        CameraError busy = new CameraError.CameraBusy(
                error.getCode() == CameraState.ERROR_MAX_CAMERAS_IN_USE
                        ? "Too many cameras are open" : "Camera in use by another client",
                error.getCause());
        cancelRecoveryDeadline();
        // Before the close, which would otherwise wait for a picture past its shutter that a
        // camera held elsewhere won't deliver, or call it cancelled.
        failPendingImage(busy);
        // A recording the close stops lets the camera go as it finalizes, and stays failed.
        mCriticalCameraFailure = true;
        closeOnMainThread();
        if (!isRecordingUnderWay()) {
            mState = State.ERROR;
            publishSnapshot();
        }
        onCameraError(busy);
    }

    /**
     * Fails the camera on a critical error: the view lets its camera go and reports the error,
     * and stays failed until it is opened again.
     */
    @MainThread
    private void failOnCriticalError(@NonNull CameraState.StateError error) {
        if (mLastCriticalCameraError != null && mLastCriticalCameraError.equals(error.getCode())) return;
        cancelBusyDeadline();
        mLastCriticalCameraError = error.getCode();
        mCriticalCameraFailure = true;
        mState = State.ERROR;
        // A view streaming beside this one goes back to streaming alone. Bound together, both
        // were unbound, so this one binds afresh if it is opened again.
        if (ConcurrentBinding.isMember(mMember)) unbindCurrentUseCases();
        letCameraGo();
        onCameraError(new IllegalStateException(
                "CameraX critical camera error " + error.getCode(), error.getCause()));
    }

    @Override public boolean hasFrontFacingCamera() {
        synchronized (mSnapshotLock) {
            if (mSnapshotProviderReady) {
                return mSnapshotHasFrontCamera;
            }
        }
        return cameraServiceHas(CameraCharacteristics.LENS_FACING_FRONT);
    }

    @Override public boolean isUsingFrontFacingCamera() {
        synchronized (mSnapshotLock) {
            return mSnapshotFrontFacing;
        }
    }

    @NonNull
    @Override public CameraView.LensFacing getLensFacing() {
        synchronized (mSnapshotLock) {
            return fromCameraX(mSnapshotLensFacing);
        }
    }

    /**
     * Asks CameraX, whose list of cameras is the one a lens is picked from. Before CameraX is
     * ready, which an app laying out its lens picker in onCreate is likely to ask before, asks
     * the camera service for the cameras CameraX will list.
     */
    @Override public boolean hasCamera(@NonNull CameraView.LensFacing lensFacing) {
        ProcessCameraProvider provider = mCameraProvider;
        if (provider == null) {
            switch (lensFacing) {
                case FRONT:
                    return cameraServiceHas(CameraCharacteristics.LENS_FACING_FRONT);
                case EXTERNAL:
                    return Build.VERSION.SDK_INT >= 23
                            && cameraServiceHas(CameraCharacteristics.LENS_FACING_EXTERNAL);
                case BACK:
                default:
                    return cameraServiceHas(CameraCharacteristics.LENS_FACING_BACK);
            }
        }
        try {
            return provider.hasCamera(selectorFor(toCameraX(lensFacing)));
        } catch (CameraInfoUnavailableException | RuntimeException error) {
            Log.w(TAG, "Unable to look for a " + lensFacing + " camera", error);
            return false;
        }
    }

    /**
     * Whether the camera service lists a camera facing this way that CameraX would list too:
     * cameras 0 and 1, and any other that streams frames, which a depth-only camera doesn't
     * (CameraX's CameraCompatibilityFilter).
     *
     * @param lensFacing a Camera2 {@link CameraCharacteristics#LENS_FACING}
     */
    @MainThread
    private boolean cameraServiceHas(int lensFacing) {
        CameraManager manager =
                (CameraManager) getContext().getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            return false;
        }
        try {
            for (String cameraId : manager.getCameraIdList()) {
                // Asked for here only until the first fetch is in: the answer can't wait for
                // it, and the provider, which does, hasn't opened a camera yet to hold the
                // camera service up.
                CameraCharacteristics characteristics = mCharacteristicsFetched
                        ? characteristicsOf(cameraId) : mCharacteristics.get(cameraId);
                if (characteristics == null) {
                    continue;
                }
                Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == lensFacing && ("0".equals(cameraId)
                        || "1".equals(cameraId) || streams(characteristics))) {
                    return true;
                }
            }
        } catch (CameraAccessException | RuntimeException error) {
            Log.w(TAG, "Unable to list the cameras", error);
        }
        return false;
    }

    /** Whether a camera says it streams frames, as CameraX asks of all but cameras 0 and 1. */
    private static boolean streams(@NonNull CameraCharacteristics characteristics) {
        int[] capabilities =
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (capabilities == null) {
            return false;
        }
        for (int capability : capabilities) {
            if (capability == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) {
                return true;
            }
        }
        return false;
    }

    /**
     * False even where the device streams both cameras together: two views preview side by side
     * here, but only one records at a time, since binding the second recording unbinds both
     * cameras and ends the first.
     */
    @MainThread
    @Override public boolean canStreamWith(@NonNull CameraView.LensFacing other) {
        return false;
    }

    /**
     * True where CameraX lists this view's camera and one facing the other way as a concurrent
     * set. The two then bind together, each with its own effects, and only a second recording
     * would end this one.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @MainThread
    @Override public boolean canPreviewBesideRecording(@NonNull CameraView.LensFacing other) {
        ProcessCameraProvider provider = mCameraProvider;
        Camera camera = mActiveCamera;
        if (provider == null || camera == null || other == CameraView.LensFacing.EXTERNAL) {
            return false;
        }
        try {
            String mine = CameraInfoAnswers.camera2(camera.getCameraInfo()).getCameraId();
            List<Map<String, Integer>> sets = new ArrayList<>();
            for (List<CameraInfo> infos : provider.getAvailableConcurrentCameraInfos()) {
                Map<String, Integer> set = new HashMap<>();
                for (CameraInfo info : infos) {
                    set.put(CameraInfoAnswers.camera2(info).getCameraId(), info.getLensFacing());
                }
                sets.add(set);
            }
            return holdsPair(sets, mine, other == CameraView.LensFacing.FRONT
                    ? CameraSelector.LENS_FACING_FRONT : CameraSelector.LENS_FACING_BACK);
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Unable to ask which cameras can stream together", error);
            return false;
        }
    }

    /**
     * Whether one of the concurrent sets, each from camera2 id to CameraX lens facing, holds the
     * camera {@code mine} and another facing {@code facing}.
     */
    @VisibleForTesting
    static boolean holdsPair(@NonNull List<Map<String, Integer>> sets, @NonNull String mine,
            int facing) {
        for (Map<String, Integer> set : sets) {
            Integer myFacing = set.get(mine);
            if (myFacing == null || myFacing == facing) {
                continue;
            }
            for (Map.Entry<String, Integer> camera : set.entrySet()) {
                if (!camera.getKey().equals(mine) && camera.getValue() == facing) {
                    return true;
                }
            }
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    @Override public void toggleCamera() {
        runOnMainThread(() -> {
            int requested = mPendingLensFacing == null ? mLensFacing : mPendingLensFacing;
            // Between the two built-in cameras, and from one plugged in to the back camera.
            setLensFacingOnMainThread(requested == CameraSelector.LENS_FACING_BACK
                    ? CameraSelector.LENS_FACING_FRONT : CameraSelector.LENS_FACING_BACK);
        });
    }

    @SuppressLint("MissingPermission")
    @Override public void setLensFacing(CameraView.LensFacing lensFacing) {
        if (lensFacing == null) throw new NullPointerException("lensFacing cannot be null");
        runOnMainThread(() -> setLensFacingOnMainThread(toCameraX(lensFacing)));
    }

    /** CameraX's lens facing for ours. CameraX marks the external one experimental. */
    @OptIn(markerClass = ExperimentalLensFacing.class)
    private static int toCameraX(@NonNull CameraView.LensFacing lensFacing) {
        switch (lensFacing) {
            case FRONT:
                return CameraSelector.LENS_FACING_FRONT;
            case EXTERNAL:
                return CameraSelector.LENS_FACING_EXTERNAL;
            case BACK:
            default:
                return CameraSelector.LENS_FACING_BACK;
        }
    }

    /** Ours for CameraX's lens facing. */
    @OptIn(markerClass = ExperimentalLensFacing.class)
    @NonNull
    private static CameraView.LensFacing fromCameraX(int lensFacing) {
        switch (lensFacing) {
            case CameraSelector.LENS_FACING_FRONT:
                return CameraView.LensFacing.FRONT;
            case CameraSelector.LENS_FACING_EXTERNAL:
                return CameraView.LensFacing.EXTERNAL;
            case CameraSelector.LENS_FACING_BACK:
            default:
                return CameraView.LensFacing.BACK;
        }
    }

    /**
     * True where a persistent recording can move to the other built-in camera: both record in the
     * same dynamic range at the same size for the quality, and no lens, photo mode, slow motion or
     * camera beside this one pins the bind. During a recording, only once it has started and until
     * it is stopping, and for the quality and shape it was set up for.
     *
     * <p>An HDR recording moves where the other camera records the same range and nothing is
     * drawn into it, as {@link #carriesRange} says.</p>
     *
     * <p>A recording with frames drawn into it moves too. It is drawn from a stream of its own by
     * the caller's {@link #mFrameEffect}, which the bind on the other camera keeps, and CameraX
     * gives that effect the other camera's stream and the same encoder's surface, as it gives
     * {@link #mRecordingHost} them for a plain recording.</p>
     *
     * <p>So does a time-lapse, which is recorded into an encoder of ours rather than CameraX's:
     * see {@link #mOwnRecording}. The render thread drawing it draws the other camera's frames
     * into the same encoder, on the same schedule. It needs GL, without which it isn't
     * recorded at all.</p>
     *
     * <p>Where the other camera records the quality at another size, which CameraX's Recorder
     * can't carry a recording on to, the recording is ours too, from API 24 and with GL: see
     * {@link #recordsOwnFor}. The other camera's frames are scaled into it.</p>
     */
    @Override
    @MainThread
    public boolean isLensSwitchWhileRecordingSupported() {
        boolean recording = isRecordingUnderWay() && mRecordingQuality != null
                && mRecordingAspectRatio != null;
        return isLensSwitchWhileRecordingSupported(
                recording ? mRecordingQuality : getQuality(),
                recording ? mRecordingAspectRatio : getAspectRatio());
    }

    /**
     * {@link #isLensSwitchWhileRecordingSupported()} for a Recorder built for this quality and
     * shape. Both cameras' sizes are the ones {@link #getVideoSize} gives, so a 4:3 recording is
     * compared at the 4:3 sizes CameraX binds, and a quality a camera lacks at the one its
     * selector falls back to.
     */
    @MainThread
    private boolean isLensSwitchWhileRecordingSupported(@NonNull CameraView.Quality quality,
            @NonNull CameraView.AspectRatio aspectRatio) {
        if (mCameraProvider == null || mActiveCamera == null || mBesideOthers
                || getSlowMotionFrameRate() > 0 || (getTimeLapseSpeed() > 1 && mGlUnavailable)
                || getLens() != null || isPhotoModeOn()
                || mLensFacing == toCameraX(CameraView.LensFacing.EXTERNAL)
                || (isRecordingUnderWay() && (!mPersistent || !mVideoStarted
                || mState == State.STOPPING))) return false;
        if (mOwnRecording != null) {
            // Drawn by us, which scales any camera's frames into the file.
            return true;
        }
        Size[] sizes = videoSizesOnBoth(quality, aspectRatio);
        if (sizes == null) return false;
        return sizes[0].equals(sizes[1]) || (!isRecordingUnderWay() && canRecordOwn());
    }

    /**
     * The sizes a recording of this quality and shape is made at on the camera bound now and on
     * the other built-in one, in that order; null where either can't say, or where the range
     * it is recorded in can't move to the other camera: see {@link #carriesRange}.
     */
    @MainThread
    @Nullable
    private Size[] videoSizesOnBoth(@NonNull CameraView.Quality quality,
            @NonNull CameraView.AspectRatio aspectRatio) {
        Camera camera = mActiveCamera;
        if (mCameraProvider == null || camera == null) return null;
        int opposite = mLensFacing == CameraSelector.LENS_FACING_BACK
                ? CameraSelector.LENS_FACING_FRONT : CameraSelector.LENS_FACING_BACK;
        try {
            CameraInfo here = camera.getCameraInfo();
            CameraInfo there = mCameraProvider.getCameraInfo(selectorFor(opposite));
            if (!carriesRange(recordingRange(here), recordingRange(there), isDrawingFrames())) {
                return null;
            }
            int ratio = recorderAspectRatio(aspectRatio);
            Size size = videoSizeOn(here, quality, ratio);
            Size other = videoSizeOn(there, quality, ratio);
            return size == null || other == null ? null : new Size[] {size, other};
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /**
     * Whether a recording of this quality and shape, started now at the camera's own pace, is
     * drawn into an encoder of ours because CameraX was found to share one stream between the
     * preview and such a recording on this camera: see {@link #sSharedStreams}. Only for one it
     * would draw through {@link #mRecordingHost}, with nothing pinning the bind and no renderer of
     * the caller's.
     */
    @MainThread
    private boolean sharesStreamFor(@NonNull CameraView.Quality quality,
            @NonNull CameraView.AspectRatio aspectRatio) {
        Camera camera = mActiveCamera;
        if (camera == null || !canRecordOwn() || mBesideOthers || getTimeLapseSpeed() > 1
                || getLens() != null || isPhotoModeOn() || isDrawingFrames()
                || !(mFrontFacing || hasViewPort())) return false;
        String key = sharingKey(camera.getCameraInfo(), quality, aspectRatio);
        synchronized (sSharedStreams) {
            return key != null && sSharedStreams.contains(key);
        }
    }

    /**
     * Notes whether the recording just started through {@link #mRecordingHost} shares one stream
     * with the preview, from whether the frames CameraX gives the host carry the camera's
     * transform: those its sharing node drew don't. See {@link #sSharedStreams}.
     */
    @MainThread
    private void noteStreamSharing() {
        FrameEffect host = mRecordingHost;
        Camera camera = mActiveCamera;
        Boolean fromCamera = host == null ? null : host.isInputFromCamera();
        if (fromCamera == null || camera == null || mRecordingQuality == null
                || mRecordingAspectRatio == null || !routesRecordingThroughHost()) return;
        String key = sharingKey(camera.getCameraInfo(), mRecordingQuality,
                mRecordingAspectRatio);
        if (key == null) return;
        synchronized (sSharedStreams) {
            if (fromCamera) {
                sSharedStreams.remove(key);
            } else if (sSharedStreams.add(key)) {
                Log.i(TAG, "CameraX shares one stream for recordings on camera " + key
                        + "; later ones are drawn once, into an encoder of ours");
            }
        }
    }

    /**
     * What {@link #sSharedStreams} knows a recording by: its camera, quality and shape, and
     * whether it is steadied, which is what makes CameraX share on the phones seen to; or null
     * where the camera can't be named.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private String sharingKey(@NonNull CameraInfo info, @NonNull CameraView.Quality quality,
            @NonNull CameraView.AspectRatio aspectRatio) {
        try {
            boolean steadied = wantsPreviewStabilization(info) || wantsVideoStabilization(info);
            return CameraInfoAnswers.camera2(info).getCameraId() + "/" + quality + "/"
                    + aspectRatio + (steadied ? "/steadied" : "");
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Forgets every stream CameraX was found to share, for tests. */
    @VisibleForTesting
    public static void resetSharedStreamsForTesting() {
        synchronized (sSharedStreams) {
            sSharedStreams.clear();
        }
    }

    /**
     * The range a stream is held to for a recording at this rate: the rate fixed, where the
     * camera holds it; else the steadiest range that reaches it, the one whose floor is highest;
     * else null, leaving the camera its own.
     */
    @VisibleForTesting
    @Nullable
    static Range<Integer> heldFrameRate(@NonNull Set<Range<Integer>> ranges, int frameRate) {
        if (frameRate <= 0) return null;
        Range<Integer> best = null;
        for (Range<Integer> range : ranges) {
            if (range.getUpper() != frameRate) continue;
            if (best == null || range.getLower() > best.getLower()) best = range;
        }
        return best;
    }

    /**
     * Whether a recording at the camera's own pace can be drawn into an encoder of ours: from API
     * 24, with GL, and in SDR, as the preview it is drawn from streams in eight bits a channel.
     */
    private boolean canRecordOwn() {
        Camera camera = mActiveCamera;
        if (Build.VERSION.SDK_INT < 24 || mGlUnavailable || camera == null) return false;
        try {
            return DynamicRange.SDR.equals(recordingRange(camera.getCameraInfo()));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * Whether a recording of this quality and shape, started now at the camera's own pace, is
     * drawn into an encoder of ours from the preview's stream rather than recorded by CameraX's
     * Recorder: only where the other built-in camera records it at another size, which the
     * Recorder can't carry it on to (see {@link OwnRecording}), so that every other recording is
     * the Recorder's as it always was. The preview streams at the recording's size meanwhile:
     * see {@link #mOwnRecordingSize}.
     */
    @MainThread
    private boolean recordsOwnFor(@NonNull CameraView.Quality quality,
            @NonNull CameraView.AspectRatio aspectRatio) {
        if (!canRecordOwn() || getTimeLapseSpeed() > 1
                || !isLensSwitchWhileRecordingSupported(quality, aspectRatio)) return false;
        Size[] sizes = videoSizesOnBoth(quality, aspectRatio);
        return sizes != null && (sOwnRecordingForced || !sizes[0].equals(sizes[1]));
    }

    /**
     * Whether a recording in one range can move to a camera that records in another: only where
     * they are the same, as CameraX streams a use case and encodes it in one range, and, for HDR,
     * only where no frames are drawn into it. A drawn HDR recording is written through CameraX's
     * stream sharing, whose bind on the next camera hands its new encoder a surface it has already
     * closed, so the video ends at the switch while the sound runs on (Galaxy S25 Ultra, CameraX
     * 1.7.0). An undrawn one is bound to the next camera on its own and goes on.
     *
     * @param here the range the recording is made in
     * @param there the range the other camera would record it in
     * @param drawn whether frames are drawn into the recording
     */
    @VisibleForTesting
    static boolean carriesRange(@NonNull DynamicRange here, @NonNull DynamicRange there,
            boolean drawn) {
        return here.equals(there) && (DynamicRange.SDR.equals(here) || !drawn);
    }

    /**
     * Whether a recording on this camera can be carried through a bind made again under it, as a
     * stream attached during the recording needs: nothing pins the bind, as a camera beside this
     * one, slow motion, a time-lapse, a photo mode or frames drawn into it do, and it is SDR.
     */
    @MainThread
    private boolean carriesThroughABind() {
        if (mCameraProvider == null || mActiveCamera == null || mBesideOthers
                || getSlowMotionFrameRate() > 0 || getTimeLapseSpeed() > 1
                || isPhotoModeOn() || isDrawingFrames()) return false;
        try {
            return DynamicRange.SDR.equals(recordingRange(mActiveCamera.getCameraInfo()));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * Feeds frames to analyze attached during the recording while it runs, with copies of the
     * frames of a stream the camera already has, drawn through GL. Until the recording has
     * started, they wait for it to.
     *
     * <p>An analysis is a camera output of its own, and most cameras hold one beside a preview, a
     * recording and a still only by CameraX sharing one stream between the preview and the
     * recording. CameraX can't start sharing under a recording already running: its bind fails
     * partway, and the recording gets no more frames. So no output is bound for them. Where an
     * effect of ours already gets every frame of a stream - the frames are drawn through a
     * renderer, or the recording is a time-lapse or is drawn by us - the frames are copied from
     * it as they come; otherwise the camera is bound again under the recording, as a lens switch
     * binds the other camera under one, with an effect on its preview alone, which shares no
     * stream and keeps the still. A copy is read back at the analysis's size and written into the
     * stream as YUV: see {@link GlFrameFeed}. This is how Camera2 feeds them too, which hands its
     * recording on to a session with the analysis beside it.</p>
     *
     * <p>Other streams attached during the recording wait for it to end, as do frames to analyze
     * where GL won't run, beside a slow-motion or HDR recording, which Camera2 can't hand on
     * either, and beside another camera. Should the camera refuse the bind with the effect, the
     * recording ends with what it has, and the streams are bound after it.</p>
     */
    @MainThread
    private void copyStreamsUnderRecording() {
        if (mGlFeed != null || !isRecordingUnderWay() || !mVideoStarted
                || mState == State.STOPPING || !mOpenRequested || mPaused || !isHostActive()) {
            return;
        }
        FrameStream.FrameSurfaceProvider frames = mFrameAnalyzer == null && mStreamAnalysis == null
                ? streamToAnalyze(mStreamsAttachedDuringRecording) : null;
        if (frames == null) return;
        if (!copiesFramesUnderRecording()) {
            Log.i(TAG, "Frames asked for during this recording wait for it to end");
            return;
        }
        mGlFeed = new GlFrameFeed(frames, previewSizeArea(getContext()));
        // Let go once the feed writes into it no more, which is what a detach waits for.
        mStreamSurfaceReleases.provided(frames);
        if (mFramesSource != null) {
            copyIntoStream();
            return;
        }
        mBindingUnderRecording = true;
        mTakingInStreams = true;
        try {
            if (!reconcileUseCases(false)) {
                // The recording ends with what it has, and the stream is bound after it.
                stopRecordingOnMainThread();
                return;
            }
            mState = State.RECORDING;
            publishSnapshot();
        } finally {
            mBindingUnderRecording = false;
            mTakingInStreams = false;
        }
    }

    /**
     * Whether frames asked for during this recording can be copied while it runs: GL runs, the
     * recording is SDR and not slow motion, the camera is bound alone, and an effect of ours
     * already gets its frames or one can be bound under the recording for them. That one draws
     * the preview in SDR, so a preview streamed in HDR, as one framing Ultra HDR pictures is,
     * keeps the frames waiting rather than changing under the recording.
     */
    @MainThread
    private boolean copiesFramesUnderRecording() {
        if (mOwnRecording != null) {
            // Drawn by an effect on the preview, which every frame of the preview's stream reaches.
            return !mGlUnavailable && mFramesSource != null;
        }
        VideoCapture<Recorder> capture = mVideoCapture;
        if (mGlUnavailable || capture == null || mSlowMotion != null || mBesideOthers
                || capture.getDynamicRange().getEncoding() != DynamicRange.ENCODING_SDR) {
            return false;
        }
        if (mFramesSource != null) return true;
        Preview preview = mPreview;
        return mPersistent && carriesThroughABind() && preview != null
                && preview.getDynamicRange().getBitDepth() != DynamicRange.BIT_DEPTH_10_BIT;
    }

    /**
     * Copies the frames the last bind gave an effect of ours into {@link #mGlFeed}, labelled for
     * the lens it bound, in place of a copy from an earlier bind. Where it gave them to none, the
     * frames wait for the recording to end.
     */
    @MainThread
    private void copyIntoStream() {
        GlFrameFeed feed = mGlFeed;
        if (feed == null) return;
        endCopy();
        FrameEffect source = mFramesSource;
        if (source == null) {
            Log.i(TAG, "Nothing of ours gets this camera's frames, so frames asked for during"
                    + " the recording wait for it to end");
            return;
        }
        GlFrameFeed.Copy copy = feed.newCopy(mSensorOrientation, mFrontFacing);
        source.addCopy(copy, mFramesFromRecordingStream);
        mGlCopy = copy;
        mGlCopySource = source;
    }

    /** Stops drawing the copy {@link #mGlFeed} is fed by, if one is drawn. */
    @MainThread
    private void endCopy() {
        GlFrameFeed.Copy copy = mGlCopy;
        FrameEffect source = mGlCopySource;
        mGlCopy = null;
        mGlCopySource = null;
        if (copy != null && source != null) source.removeCopy(copy);
    }

    /**
     * Stops feeding the stream attached during the recording, as the recording ends or the
     * stream is detached. The stream's surface counts as let go once nothing more is written
     * into it.
     */
    @MainThread
    private void stopCopying() {
        GlFrameFeed feed = mGlFeed;
        if (feed == null) return;
        mGlFeed = null;
        endCopy();
        FrameStream.FrameSurfaceProvider stream = feed.stream();
        feed.close(() -> mMainExecutor.execute(() -> mStreamSurfaceReleases.released(stream)));
    }

    /**
     * Forgets the streams attached during a recording that has ended, which the bind after it
     * binds as it binds any other, and stops feeding the one fed during it.
     */
    @MainThread
    private void endStreamsAttachedDuringRecording() {
        stopCopying();
        mStreamsAttachedDuringRecording.clear();
    }

    /**
     * An area no larger than the preview size CameraX's stream combinations are given in, which
     * it takes from the largest screen, up to 1080p: the smallest screen's, up to 1080p, which a
     * screen CameraX leaves out can only make smaller.
     */
    @SuppressWarnings("deprecation")
    @AnyThread
    static long previewSizeArea(@NonNull Context context) {
        long area = 1920L * 1080L;
        DisplayManager displays = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (displays == null) return area;
        for (Display display : displays.getDisplays()) {
            Point size = new Point();
            display.getRealSize(size);
            if (size.x > 0 && size.y > 0) area = Math.min(area, (long) size.x * size.y);
        }
        return area;
    }

    @SuppressLint("MissingPermission")
    private void setLensFacingOnMainThread(int lensFacing) {
        if (!isLensAvailable(lensFacing)) return;
        if (isRecordingUnderWay() && mPersistent && lensFacing != mLensFacing
                && lensFacing != toCameraX(CameraView.LensFacing.EXTERNAL)
                && isLensSwitchWhileRecordingSupported()) {
            int old = mLensFacing;
            mBindingUnderRecording = true;
            try {
                setRequestedLens(lensFacing);
                if (!reconcileUseCases(false)) {
                    setRequestedLens(old);
                    mPendingLensFacing = lensFacing;
                    if (!reconcileUseCases(false)) {
                        stopRecordingOnMainThread();
                        return;
                    }
                }
                if (mOwnRecording != null && !drawOwnRecording()) {
                    // Nothing draws the time-lapse on the camera bound now, so it ends with what
                    // it has.
                    Log.w(TAG, "Nothing draws the time-lapse on this camera; stopping it");
                    stopRecordingOnMainThread();
                    return;
                }
                mState = State.RECORDING;
                publishSnapshot();
            } finally {
                mBindingUnderRecording = false;
            }
            return;
        }
        if (isRecordingUnderWay()) {
            mPendingLensFacing = lensFacing;
            Log.i(TAG, "Deferring CameraX lens switch until recording finalizes");
            return;
        }
        if (mPendingImageFile != null && mPendingImageExposed) {
            // A rebind would abort the picture, which keeps the lens it was exposed on.
            mPendingLensFacing = lensFacing;
            Log.i(TAG, "Deferring CameraX lens switch until the picture is in");
            return;
        }
        if (lensFacing == mLensFacing) return;
        setRequestedLens(lensFacing);
        mGeneration++;
        publishSnapshot();
        if (mOpenRequested && !isRecordingUnderWay()) reconcileUseCases(true);
    }

    /** Asks for a lens, keeping {@link #mFrontFacing} in step with it. */
    private void setRequestedLens(int lensFacing) {
        mLensFacing = lensFacing;
        mFrontFacing = lensFacing == CameraSelector.LENS_FACING_FRONT;
    }

    private boolean isLensAvailable(int lensFacing) {
        ProcessCameraProvider provider = mCameraProvider;
        if (provider == null) return true;
        try {
            if (provider.hasCamera(selectorFor(lensFacing))) return true;
            Log.w(TAG, "Ignoring lens switch because the requested camera is unavailable");
        } catch (CameraInfoUnavailableException | RuntimeException error) {
            Log.w(TAG, "Unable to validate requested camera", error);
        }
        return false;
    }

    /**
     * Turns to another lens when the one asked for is missing, as Camera2 and the old camera API
     * open the only camera there is: the other built-in lens for a missing front or back one, and
     * the back lens (or the front, with no back) for an external camera that isn't plugged in. A
     * lens asked for before CameraX could list its cameras was taken on trust, so this is checked
     * once it can, and again at each bind.
     */
    @MainThread
    @OptIn(markerClass = ExperimentalLensFacing.class)
    private void fallBackToALensThereIs(@NonNull ProcessCameraProvider provider) {
        int opens;
        try {
            opens = lensToOpen(mLensFacing,
                    provider.hasCamera(selectorFor(CameraSelector.LENS_FACING_FRONT)),
                    provider.hasCamera(selectorFor(CameraSelector.LENS_FACING_BACK)),
                    provider.hasCamera(selectorFor(CameraSelector.LENS_FACING_EXTERNAL)));
        } catch (CameraInfoUnavailableException | RuntimeException error) {
            Log.w(TAG, "Unable to list the cameras", error);
            return;
        }
        if (opens == mLensFacing) return;
        Log.w(TAG, "No camera found for lens facing " + fromCameraX(mLensFacing));
        setRequestedLens(opens);
        publishSnapshot();
    }

    /**
     * The CameraX lens to open for the one asked for: itself where the device has it; for a
     * missing front or back lens, the other; for a missing external camera, the back lens, or the
     * front with no back. With none of those, the request stands, and the bind reports the
     * failure.
     */
    @VisibleForTesting
    @OptIn(markerClass = ExperimentalLensFacing.class)
    static int lensToOpen(int asked, boolean hasFront, boolean hasBack, boolean hasExternal) {
        if (asked == CameraSelector.LENS_FACING_EXTERNAL) {
            if (hasExternal) return asked;
            if (hasBack) return CameraSelector.LENS_FACING_BACK;
            return hasFront ? CameraSelector.LENS_FACING_FRONT : asked;
        }
        boolean front = asked == CameraSelector.LENS_FACING_FRONT;
        return lensToOpen(front, hasFront, hasBack) ? CameraSelector.LENS_FACING_FRONT
                : CameraSelector.LENS_FACING_BACK;
    }

    /**
     * Whether to open the front lens: the one asked for where the device has it, otherwise the
     * other where it has that. With neither, the request stands, and the bind reports the failure.
     */
    @VisibleForTesting
    static boolean lensToOpen(boolean frontAsked, boolean hasFront, boolean hasBack) {
        if (frontAsked ? hasFront : hasBack) return frontAsked;
        if (frontAsked ? hasBack : hasFront) return !frontAsked;
        return frontAsked;
    }

    private void applyPendingLensFacing() {
        Integer lensFacing = mPendingLensFacing;
        mPendingLensFacing = null;
        if (lensFacing == null || lensFacing == mLensFacing || !isLensAvailable(lensFacing)) return;
        setRequestedLens(lensFacing);
        mGeneration++;
    }

    /** Whether the bind after a recording keeps the lens it recorded with. */
    private boolean keepsLensAfterRecording() {
        Integer lensFacing = mPendingLensFacing;
        return lensFacing == null || lensFacing == mLensFacing || !isLensAvailable(lensFacing);
    }

    /**
     * Binds the picture session again once a recording is over. On the same lens the preview is
     * carried back to the picture session's crop; a new lens is a new picture, which snaps.
     */
    @MainThread
    private void rebindAfterRecording(boolean sameLens) {
        if (sameLens) expectPreviewTransition();
        reconcileUseCases(false);
    }

    /** Whether a followed subject holds the camera's regions, so letting it go owes a cancel. */
    private boolean mSubjectAreaActive;

    /** Whether the camera is still answering the last subject area. */
    private boolean mSubjectActionRunning;

    /**
     * The newest subject area, kept while the camera answers the last one. Each area is a focus
     * search, and starting a new one cancels the old before it can converge, so a moving subject
     * is followed one finished search at a time with only the latest position queued.
     */
    @Nullable private Rect mPendingSubjectArea;

    @Override public void focus(Rect focus, Rect metering) {
        if (focus == null || metering == null) return;
        runOnMainThread(() -> focusOnMainThread(focus, metering));
    }

    private void focusOnMainThread(@NonNull Rect focus, @NonNull Rect metering) {
        Camera camera = mActiveCamera;
        Preview preview = mPreview;
        int width = getWidth();
        int height = getHeight();
        if (camera == null || preview == null || width <= 0 || height <= 0) return;
        SurfaceOrientedMeteringPointFactory factory = meteringPointFactory(width, height, preview);
        if (factory == null) return;
        mFocusedArea = new Rect(metering);
        mFocusedFocusArea = new Rect(focus);
        MeteringPoint focusPoint = meteringPoint(factory, focus, width, height);
        CameraView.Metering chosen = getMetering();
        if (isFocusManual()) {
            // Focused by hand, a tap meters but the lens stays where the app put it, so there is
            // no focus to report. The app's metering stands, as below.
            FocusMeteringAction.Builder meterOnly = null;
            if (chosen == CameraView.Metering.MATRIX) {
                meterOnly = new FocusMeteringAction.Builder(
                        meteringPoint(factory, metering, width, height),
                        FocusMeteringAction.FLAG_AE | FocusMeteringAction.FLAG_AWB);
            } else {
                for (MeteringAreas.Area area : MeteringAreas.forMetering(chosen, mFocusedArea, 1)) {
                    MeteringPoint point = meteringPoint(factory, area.rect, width, height);
                    if (meterOnly == null) {
                        meterOnly = new FocusMeteringAction.Builder(point,
                                FocusMeteringAction.FLAG_AE);
                    } else {
                        meterOnly.addPoint(point, FocusMeteringAction.FLAG_AE);
                    }
                }
            }
            if (meterOnly != null) {
                FocusMeteringAction action = meterOnly.build();
                if (camera.getCameraInfo().isFocusMeteringSupported(action)) {
                    camera.getCameraControl().startFocusAndMetering(action);
                }
            }
            return;
        }
        FocusMeteringAction.Builder builder =
                new FocusMeteringAction.Builder(focusPoint, FocusMeteringAction.FLAG_AF);
        if (chosen == CameraView.Metering.MATRIX) {
            builder.addPoint(meteringPoint(factory, metering, width, height),
                    FocusMeteringAction.FLAG_AE | FocusMeteringAction.FLAG_AWB);
        } else {
            // The app's metering stands, with a spot moved to the new point.
            for (MeteringAreas.Area area : MeteringAreas.forMetering(chosen, mFocusedArea, 1)) {
                builder.addPoint(meteringPoint(factory, area.rect, width, height),
                        FocusMeteringAction.FLAG_AE);
            }
        }
        boolean hold = holdsFocus();
        if (hold) {
            // Focused there and held, rather than let go after CameraX's few seconds.
            builder.disableAutoCancel();
        }
        FocusMeteringAction action = builder.build();
        mMainHandler.removeCallbacks(mReapplyMetering);
        mStandingAction = hold;
        mFocusHoldApplied = hold;
        mAppliedAreas = null;
        if (!hold && chosen != CameraView.Metering.MATRIX) {
            // Cancelling itself takes the app's metering with it, so it stands again after.
            mMainHandler.postDelayed(mReapplyMetering, TAP_AUTO_CANCEL_MILLIS + 250);
        }
        if (!camera.getCameraInfo().isFocusMeteringSupported(action)) {
            Log.d(TAG, "Focus/metering action is not supported by this camera");
            return;
        }
        ListenableFuture<FocusMeteringResult> result = camera.getCameraControl().startFocusAndMetering(action);
        onFocusRequested(focus);
        result.addListener(() -> {
            boolean locked = false;
            try {
                locked = result.get().isFocusSuccessful();
                Log.d(TAG, locked ? "Successfully focused" : "Focus completed without a lock");
            } catch (ExecutionException e) {
                Log.w(TAG, "Focus/metering failed", e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Log.w(TAG, "Focus/metering interrupted", e);
            }
            onFocusCompleted(locked);
        }, mMainExecutor);
    }

    /**
     * The preview's stream, which taps are placed on: a metering point spans the whole of the
     * stream it is made for, in the sensor's orientation, and the view shows that stream
     * center-cropped, so a view of another shape shows only part of it. The size is the one
     * {@link SurfaceOrientedMeteringPointFactory} takes the stream's shape from. A view port's
     * crop is that same center crop.
     */
    @MainThread
    @Nullable
    @Override
    protected RectF getAreaFrame() {
        Preview preview = mPreview;
        ResolutionInfo information = preview == null ? null : preview.getResolutionInfo();
        if (information == null) return null;
        Size resolution = information.getResolution();
        return new RectF(0, 0, resolution.getWidth(), resolution.getHeight());
    }

    @Override public boolean isFocusSupported() {
        Camera camera = mActiveCamera;
        Preview preview = mPreview;
        int width = getWidth();
        int height = getHeight();
        if (camera == null || preview == null || width <= 0 || height <= 0) return false;
        SurfaceOrientedMeteringPointFactory factory = meteringPointFactory(width, height, preview);
        if (factory == null) return false;
        // Asked with a point rather than in the abstract, because that is the only question
        // CameraX answers: support depends on the lens the point would land on.
        MeteringPoint center = factory.createPoint(0.5f, 0.5f);
        return camera.getCameraInfo().isFocusMeteringSupported(
                new FocusMeteringAction.Builder(center, FocusMeteringAction.FLAG_AF).build());
    }

    /** Frames come from a streaming Preview, and the subject needs a focus or metering point. */
    @Override public boolean isSubjectTrackingSupported() {
        Camera camera = mActiveCamera;
        Preview preview = mPreview;
        int width = getWidth();
        int height = getHeight();
        if (camera == null || preview == null || width <= 0 || height <= 0
                || !isFrameAnalysisSupported()) {
            return false;
        }
        SurfaceOrientedMeteringPointFactory factory = meteringPointFactory(width, height, preview);
        if (factory == null) return false;
        MeteringPoint center = factory.createPoint(0.5f, 0.5f);
        return camera.getCameraInfo().isFocusMeteringSupported(new FocusMeteringAction.Builder(
                center, FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE).build());
    }

    @MainThread
    @Override protected void setSubjectArea(@Nullable Rect area) {
        if (area != null) {
            if (mSubjectActionRunning) {
                mPendingSubjectArea = area;
            } else {
                startSubjectAction(area);
            }
            return;
        }
        mPendingSubjectArea = null;
        Camera camera = mActiveCamera;
        if (mSubjectAreaActive && camera != null) {
            camera.getCameraControl().cancelFocusAndMetering();
        }
        mSubjectAreaActive = false;
    }

    /**
     * Focuses, meters and balances on the subject until told otherwise. Auto-cancel is off, since
     * a subject standing still sends no new area and must not lose its focus after five seconds.
     */
    @MainThread
    private void startSubjectAction(@NonNull Rect area) {
        Camera camera = mActiveCamera;
        Preview preview = mPreview;
        int width = getWidth();
        int height = getHeight();
        if (camera == null || preview == null || width <= 0 || height <= 0) return;
        SurfaceOrientedMeteringPointFactory factory = meteringPointFactory(width, height, preview);
        if (factory == null) return;
        MeteringPoint point = factory.createPoint(
                CameraXMath.toSurfaceCoordinate(area.centerX(), width),
                CameraXMath.toSurfaceCoordinate(area.centerY(), height),
                CameraXMath.toMeteringSize(area));
        FocusMeteringAction action = new FocusMeteringAction.Builder(point,
                FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE
                        | FocusMeteringAction.FLAG_AWB)
                .disableAutoCancel()
                .build();
        if (!camera.getCameraInfo().isFocusMeteringSupported(action)) return;
        mSubjectAreaActive = true;
        mSubjectActionRunning = true;
        ListenableFuture<FocusMeteringResult> result =
                camera.getCameraControl().startFocusAndMetering(action);
        result.addListener(() -> {
            mSubjectActionRunning = false;
            Rect next = mPendingSubjectArea;
            mPendingSubjectArea = null;
            if (next != null && mSubjectAreaActive) {
                startSubjectAction(next);
            }
        }, mMainExecutor);
    }

    /**
     * A factory for metering points on the preview, or null while CameraX has no stream bound for
     * it. The factory reads the bound stream's size, and throws without one; a tap that came then
     * would throw out of {@link CameraView#onTouchEvent}.
     */
    @AnyThread
    @Nullable
    private static SurfaceOrientedMeteringPointFactory meteringPointFactory(int width, int height,
            @NonNull Preview preview) {
        try {
            return new SurfaceOrientedMeteringPointFactory(width, height, preview);
        } catch (IllegalStateException unbound) {
            Log.w(TAG, "Nothing is metered: " + unbound.getMessage());
            return null;
        }
    }

    @Override public void setZoomRatio(float zoomRatio) {
        runOnMainThread(() -> {
            mZoomRatio = zoomRatio;
            applyZoomOnMainThread();
        });
    }

    /**
     * Asks the bound camera for the zoom.
     *
     * <p>Reported straight away, as the other backends report it, rather than once the camera
     * confirms it: CameraX cancels every request a newer one replaces, which during a pinch is
     * every step but the last. A cancelled request is left for the next one, or for the camera
     * opening, to carry. Only one the camera fails goes back to the last zoom it confirmed.</p>
     */
    private void applyZoomOnMainThread() {
        Camera camera = mActiveCamera;
        CameraLens lens = activeLens();
        if (lens != null) {
            // Every stream shows all of the lens picked; the logical camera's zoom stays at 1,
            // where it neither crops nor asks for a lens of its own.
            mZoomRatio = lens.getZoomRatio();
            reportZoomRatio(mZoomRatio);
            if (camera != null) {
                camera.getCameraControl().setZoomRatio(1f);
            }
            return;
        }
        float[] zoom = camera == null ? null : CameraInfoAnswers.zoomRange(camera.getCameraInfo());
        if (zoom != null) {
            mZoomRatio = ZoomMath.clamp(mZoomRatio, zoom[0], zoom[1]);
        }
        reportZoomRatio(mZoomRatio);
        if (camera == null || zoom == null) {
            // Nothing bound to ask, so the next bind applies it.
            return;
        }

        CameraControl control = camera.getCameraControl();
        float requested = mZoomRatio;
        ZOOM_EXECUTOR.execute(() -> requestZoom(control, requested));
    }

    /**
     * Asks CameraX for a zoom, and goes back to the last zoom confirmed if the camera fails it. A
     * request that reaches a camera already let go is cancelled, as one a newer request replaced
     * is.
     */
    @WorkerThread
    private void requestZoom(@NonNull CameraControl control, float requested) {
        ListenableFuture<Void> result = control.setZoomRatio(requested);
        result.addListener(() -> {
            try {
                result.get();
                mConfirmedZoomRatio = requested;
                mLensGeometry.setZoomRatio(requested);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof CameraControl.OperationCanceledException) {
                    return;
                }
                Log.w(TAG, "Zoom request failed", e.getCause());
                if (mZoomRatio == requested) {
                    mZoomRatio = mConfirmedZoomRatio;
                    reportZoomRatio(mZoomRatio);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Log.w(TAG, "Zoom request interrupted", e);
            }
        }, mMainExecutor);
    }

    private void reportZoomRatio(float zoomRatio) {
        // Only the ratio, rather than a whole snapshot: a pinch asks for one every frame.
        synchronized (mSnapshotLock) {
            mSnapshotZoomRatio = zoomRatio;
        }
        onZoomChanged(zoomRatio);
    }

    @Override public float getZoomRatio() {
        // Answered at once for a lens just picked, ahead of the rebind that publishes it.
        CameraLens lens = activeLens();
        if (lens != null) return lens.getZoomRatio();
        synchronized (mSnapshotLock) {
            return mSnapshotZoomRatio;
        }
    }

    @Override public float getMinZoomRatio() {
        CameraLens lens = activeLens();
        if (lens != null) return lens.getZoomRatio();
        synchronized (mSnapshotLock) {
            return mSnapshotMinZoomRatio;
        }
    }

    @Override public float getMaxZoomRatio() {
        CameraLens lens = activeLens();
        if (lens != null) return lens.getZoomRatio();
        synchronized (mSnapshotLock) {
            return mSnapshotMaxZoomRatio;
        }
    }

    @NonNull @Override public float[] getZoomPresets() {
        CameraLens lens = activeLens();
        if (lens != null) return new float[] {lens.getZoomRatio()};
        synchronized (mSnapshotLock) {
            return mSnapshotZoomPresets.clone();
        }
    }

    @NonNull @Override public List<CameraLens> getLenses() {
        synchronized (mSnapshotLock) {
            return mSnapshotLenses;
        }
    }

    @Override public void setLens(@Nullable CameraLens lens) {
        CameraLens before = activeLens();
        super.setLens(lens);
        CameraLens after = activeLens();
        // Unchanged, a rebind would only stall the preview.
        if (before == null ? after == null : before.equals(after)) return;
        rebindConfiguration();
    }

    /** The physical lenses behind a camera, read as the camera2 backend reads them. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @NonNull
    private List<CameraLens> lensesOf(@NonNull CameraInfo cameraInfo) {
        String cameraId = CameraInfoAnswers.camera2(cameraInfo).getCameraId();
        synchronized (mLensLock) {
            if (!cameraId.equals(mLensesCameraId)) {
                CameraCharacteristics camera = characteristicsOf(cameraId);
                if (camera == null) {
                    // Not fetched yet, on the main thread: none until they are.
                    return Collections.emptyList();
                }
                try {
                    List<CameraLens> lenses = new ArrayList<>();
                    for (CameraLens lens
                            : Camera2Module.lenses(cameraId, this::characteristicsOf)) {
                        CameraCharacteristics physical =
                                characteristicsOf(lens.getPhysicalCameraId());
                        if (physical != null && streamsFromLens(camera, physical)) {
                            lenses.add(lens);
                        }
                    }
                    // A choice of one is no choice.
                    mLenses = lenses.size() < 2 ? Collections.emptyList()
                            : Collections.unmodifiableList(lenses);
                } catch (CameraAccessException | RuntimeException error) {
                    Log.w(TAG, "Unable to read the lenses of camera " + cameraId, error);
                    mLenses = Collections.emptyList();
                }
                mLensesCameraId = cameraId;
            }
            return mLenses;
        }
    }

    /**
     * The physical camera the lens picked streams from, where it is one of this camera's, or
     * null for every stream to come from the camera as a whole.
     */
    @Nullable
    private String lensIdFor(@Nullable CameraInfo cameraInfo) {
        CameraLens lens = getLens();
        if (lens == null || cameraInfo == null) {
            return null;
        }
        return lensesOf(cameraInfo).contains(lens) ? lens.getPhysicalCameraId() : null;
    }

    /** Draws a use case's stream from one physical lens, where one is picked. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static void applyLens(@NonNull ExtendableBuilder<?> builder,
            @Nullable String physicalCameraId) {
        if (physicalCameraId != null && Build.VERSION.SDK_INT >= 28) {
            new Camera2Interop.Extender<>(builder).setPhysicalCameraId(physicalCameraId);
        }
    }

    /**
     * Whether CameraX can stream from a lens. Where the camera lists stream use cases, CameraX
     * gives each stream one, whatever the stream asks for, and a lens that lists none of its own
     * refuses the session, as the API 37 emulator's do.
     */
    @VisibleForTesting
    static boolean streamsFromLens(@NonNull CameraCharacteristics camera,
            @NonNull CameraCharacteristics lens) {
        if (Build.VERSION.SDK_INT < 33 || !contains(
                camera.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE)) {
            return true;
        }
        long[] useCases = lens.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES);
        if (useCases == null) {
            return false;
        }
        for (long useCase : useCases) {
            if (useCase == CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW) {
                return true;
            }
        }
        return false;
    }

    /**
     * The zoom stops a camera's lenses suggest, read as the camera2 backend reads them.
     *
     * <p>Worked out again only when the camera or its range changes: each lens costs a lookup,
     * and a snapshot is published far more often than that.</p>
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @NonNull
    private float[] zoomPresets(@NonNull CameraInfo cameraInfo, float minRatio, float maxRatio) {
        String cameraId = CameraInfoAnswers.camera2(cameraInfo).getCameraId();
        String key = cameraId + ':' + minRatio + ':' + maxRatio;
        if (!key.equals(mZoomPresetsKey)) {
            float[] presets;
            try {
                presets = Camera2Module.zoomPresets(
                        cameraId, this::characteristicsOf, minRatio, maxRatio);
            } catch (CameraAccessException error) {
                Log.w(TAG, "Unable to read the lenses of camera " + cameraId, error);
                presets = ZoomMath.presets(minRatio, maxRatio, new float[0], false);
            }
            if (presets == null) {
                // Not fetched yet, on the main thread: the range's own stops until they are.
                return ZoomMath.presets(minRatio, maxRatio, new float[0], false);
            }
            mZoomPresets = presets;
            mZoomPresetsKey = key;
        }
        return mZoomPresets;
    }

    @Override public boolean hasFlash() {
        synchronized (mSnapshotLock) {
            return mSnapshotHasFlash;
        }
    }

    @Override public void setFlash(CameraView.Flash flash) {
        super.setFlash(flash);
        // A burst keeps the flash off, and puts this mode back once it finishes.
        runOnMainThread(() -> {
            if (mImageCapture != null && mBurst == null) mImageCapture.setFlashMode(getFlashMode());
        });
    }

    @Override public void setDynamicRange(CameraView.DynamicRange dynamicRange) {
        if (dynamicRange == null) throw new NullPointerException("dynamicRange cannot be null");
        // Unchanged, a rebind would only stall the preview.
        if (dynamicRange == getDynamicRange()) return;
        if (dynamicRange == CameraView.DynamicRange.LOG) {
            // Log is encoded from HLG frames the library draws itself, and CameraX's effects
            // hand the library SDR frames, so the camera2 backend records it, as the view hands
            // the camera over once this is set.
            if (!isDynamicRangeSupported(dynamicRange)) {
                Log.w(TAG, "Ignoring a log request, which this camera cannot record");
                return;
            }
            super.setDynamicRange(dynamicRange);
            return;
        }
        if (dynamicRange == CameraView.DynamicRange.HDR && mActiveCamera != null
                && !supportsHdr(mActiveCamera.getCameraInfo())) {
            Log.w(TAG, "Ignoring HDR request because the active camera does not support it");
            return;
        }
        super.setDynamicRange(dynamicRange);
        if (dynamicRange == CameraView.DynamicRange.HDR && isLowLightBoostEnabled()) {
            setLowLightBoostEnabled(false);
        }
        rebindConfiguration();
    }

    @Override public boolean isDynamicRangeSupported(CameraView.DynamicRange dynamicRange) {
        if (dynamicRange == null) return false;
        if (dynamicRange == CameraView.DynamicRange.SDR) return true;
        if (dynamicRange == CameraView.DynamicRange.LOG) return recordsLogThroughCamera2();
        synchronized (mSnapshotLock) {
            return mSnapshotHdrSupported;
        }
    }

    /**
     * Whether the bound camera writes pictures in a colour space, which is what the camera2
     * backend asks of its camera: the colour space listed for JPEG, from API 34, when a session
     * can first be told about one.
     */
    @AnyThread
    @Override public boolean isColorSpaceSupported(CameraView.ColorSpace colorSpace) {
        if (colorSpace == CameraView.ColorSpace.SRGB) return true;
        if (colorSpace != CameraView.ColorSpace.DISPLAY_P3 || Build.VERSION.SDK_INT < 34) {
            return false;
        }
        synchronized (mSnapshotLock) {
            return mSnapshotDisplayP3Supported;
        }
    }

    @Override public void setColorSpace(CameraView.ColorSpace colorSpace) {
        CameraView.ColorSpace before = getColorSpace();
        super.setColorSpace(colorSpace);
        if (getColorSpace() != before) {
            // The colour space belongs to the session, so it takes hold on the next bind.
            rebindConfiguration();
        }
    }

    /**
     * Whether a camera's colour space profiles list a colour space for an image format, read as
     * the camera2 backend reads them.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static boolean listsColorSpace(@NonNull CameraInfo cameraInfo,
            @NonNull CameraView.ColorSpace colorSpace, int format) {
        if (Build.VERSION.SDK_INT < 34) return false;
        try {
            return Camera2Module.listsColorSpace(
                    CameraInfoAnswers.camera2(cameraInfo).getCameraCharacteristic(
                            CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES),
                    colorSpace, format);
        } catch (RuntimeException | LinkageError error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its colour space profiles", error);
            return false;
        }
    }

    /**
     * The colour space to name to the camera's session, or null to leave the session as it is,
     * which is sRGB.
     *
     * <p>A camera that does not list the colour space for JPEG is not asked for it: a lens switch
     * can land on one, and its session stays sRGB while the request stands for the next camera
     * that can. A 10-bit stream is BT.2020, so a session with one leaves its colour space alone,
     * as the camera2 backend's does, and so does a vendor extension's.</p>
     *
     * @param tenBit whether any output will stream in a 10-bit range
     */
    @MainThread
    @Nullable private CameraView.ColorSpace sessionColorSpace(@NonNull CameraInfo cameraInfo,
            boolean tenBit) {
        CameraView.ColorSpace colorSpace = getColorSpace();
        if (colorSpace == CameraView.ColorSpace.SRGB) return null;
        if (mBesideOthers) {
            // Cameras bound together go through one bind of use cases, which names no colour
            // space.
            Log.w(TAG, "Beside another camera, this session leaves its colour space alone");
            return null;
        }
        if (!listsColorSpace(cameraInfo, colorSpace, ImageFormat.JPEG)) {
            Log.w(TAG, "This camera cannot record in " + colorSpace + ", so its session is sRGB");
            return null;
        }
        if (tenBit) {
            Log.w(TAG, "An HDR stream is BT.2020, so this session leaves its colour space alone");
            return null;
        }
        if (mBindsOwnPhotoMode) {
            // The camera's own photo mode builds its own session, which says nothing of colour
            // spaces.
            Log.w(TAG, "A photo mode's session leaves its colour space alone");
            return null;
        }
        return colorSpace;
    }

    /** The photo modes a phone maker's processing can run, in the order they are asked about. */
    private static final int[] OWN_PHOTO_MODES = {
            CameraView.PhotoMode.BACKGROUND_BLUR,
            CameraView.PhotoMode.HDR,
            CameraView.PhotoMode.NIGHT,
            CameraView.PhotoMode.FACE_RETOUCH,
            CameraView.PhotoMode.AUTO,
    };

    @AnyThread
    @Override protected boolean offersOwnPhotoMode(@CameraView.PhotoMode int photoMode) {
        synchronized (mSnapshotLock) {
            return mSnapshotPhotoModes.contains(photoMode);
        }
    }

    @AnyThread
    @Override protected boolean ownPhotoModeWritesUltraHdr() {
        if (getOwnPhotoMode() != CameraView.PhotoMode.HDR) return false;
        synchronized (mSnapshotLock) {
            return mSnapshotOwnHdrWritesUltraHdr;
        }
    }

    /**
     * Binds again around the new mode: through the camera's own processing, or an ordinary bind,
     * with the frames drawn or not to match.
     */
    @MainThread
    @Override protected void onPhotoModeChanged() {
        if (mDestroyed) return;
        applyFrameEffectForPhotoMode();
        if (mOpenRequested && !isRecordingUnderWay() && !mPaused && isHostActive()) {
            reconcileUseCases(true);
        }
    }

    @MainThread
    @Override protected void onFrameDrawingChanged() {
        runOnMainThread(this::applyFrameEffect);
    }

    /**
     * Lets the effect go if what is to be drawn no longer matches it, for a caller that binds
     * again anyway, which brings up the one wanted.
     */
    @MainThread
    private void applyFrameEffectForPhotoMode() {
        FrameEffect effect = mFrameEffect;
        if (effect == null) return;
        FrameRenderer renderer = getDrawingRenderer();
        CameraTextureProvider textureProvider = getDrawingTextureProvider();
        if ((renderer != null || textureProvider != null)
                && effect.usesTextureFrom(textureProvider)) {
            effect.setFrameRenderer(renderer);
        } else {
            releaseFrameEffect();
        }
    }

    /** CameraX's name for a photo mode. */
    @VisibleForTesting
    static int toExtensionMode(@CameraView.PhotoMode int photoMode) {
        switch (photoMode) {
            case CameraView.PhotoMode.BACKGROUND_BLUR: return ExtensionMode.BOKEH;
            case CameraView.PhotoMode.HDR: return ExtensionMode.HDR;
            case CameraView.PhotoMode.NIGHT: return ExtensionMode.NIGHT;
            case CameraView.PhotoMode.FACE_RETOUCH: return ExtensionMode.FACE_RETOUCH;
            case CameraView.PhotoMode.AUTO: return ExtensionMode.AUTO;
            case CameraView.PhotoMode.NONE:
            default: return ExtensionMode.NONE;
        }
    }

    @Override public boolean isFrontVideoMirrored() {
        return true;
    }

    @Override public void setStabilizationEnabled(boolean enabled) {
        // Unchanged, a rebind would only stall the preview. Dropping a mode picked is a change.
        if (enabled == isStabilizationEnabled() && getPickedStabilizationMode() == null) return;
        if (enabled && mActiveCamera != null && !isStabilizationSupported()) {
            Log.w(TAG, "Ignoring stabilization because the active camera does not support it");
            return;
        }
        super.setStabilizationEnabled(enabled);
        rebindConfiguration();
    }

    @Override protected boolean hasActiveCamera() {
        return mActiveCamera != null;
    }

    @Override public void setStabilizationMode(@NonNull CameraView.StabilizationMode mode) {
        // The pick, not the mode reported: OFF picked asks for more than the switch turned off.
        CameraView.StabilizationMode before = getPickedStabilizationMode();
        super.setStabilizationMode(mode);
        // Unchanged, a rebind would only stall the preview.
        if (getPickedStabilizationMode() != before) rebindConfiguration();
    }

    @NonNull @Override
    public Set<CameraView.StabilizationMode> getSupportedStabilizationModes() {
        Set<CameraView.StabilizationMode> modes = EnumSet.of(CameraView.StabilizationMode.OFF);
        synchronized (mSnapshotLock) {
            if (mSnapshotVideoStabilizationSupported) modes.add(CameraView.StabilizationMode.STANDARD);
            if (mSnapshotPreviewStabilizationSupported) modes.add(CameraView.StabilizationMode.PREVIEW);
            if (mSnapshotOpticalStabilizationSupported) modes.add(CameraView.StabilizationMode.OPTICAL);
        }
        return modes;
    }

    /** What turning stabilization on applies first, as {@link #createDisplayPreview} does. */
    @NonNull @Override
    protected CameraView.StabilizationMode bestStabilizationMode() {
        synchronized (mSnapshotLock) {
            if (mSnapshotPreviewStabilizationSupported) return CameraView.StabilizationMode.PREVIEW;
            if (mSnapshotVideoStabilizationSupported) return CameraView.StabilizationMode.STANDARD;
        }
        return CameraView.StabilizationMode.OFF;
    }

    @Override public void setNoiseReduction(@NonNull CameraView.ProcessingLevel level) {
        CameraView.ProcessingLevel before = getNoiseReduction();
        super.setNoiseReduction(level);
        if (getNoiseReduction() != before) rebindConfiguration();
    }

    @NonNull @Override public Set<CameraView.ProcessingLevel> getSupportedNoiseReductions() {
        synchronized (mSnapshotLock) {
            return EnumSet.copyOf(mSnapshotNoiseReductions);
        }
    }

    @Override public void setSharpening(@NonNull CameraView.ProcessingLevel level) {
        CameraView.ProcessingLevel before = getSharpening();
        super.setSharpening(level);
        if (getSharpening() != before) rebindConfiguration();
    }

    @NonNull @Override public Set<CameraView.ProcessingLevel> getSupportedSharpenings() {
        synchronized (mSnapshotLock) {
            return EnumSet.copyOf(mSnapshotSharpenings);
        }
    }

    /**
     * Sets the noise reduction, sharpening and a picked optical or OFF stabilization on a use
     * case's requests, through the camera2 camera underneath CameraX, which has no API of its own
     * for them. AUTO, or a level the camera does not list, leaves CameraX's own. Every use case
     * carries the same values, which CameraX merges into one request.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void applyCaptureOptions(@NonNull ExtendableBuilder<?> builder,
            @Nullable CameraInfo cameraInfo) {
        CameraCharacteristics characteristics =
                cameraInfo == null ? null : cameraCharacteristics(cameraInfo);
        if (characteristics == null) {
            return;
        }
        Camera2Interop.Extender<?> extender = new Camera2Interop.Extender<>(builder);
        CameraView.ProcessingLevel noiseReduction = getNoiseReduction();
        Integer noiseReductionMode = Camera2Module.processingMode(noiseReduction);
        if (noiseReductionMode != null && Camera2Module.processingLevels(characteristics.get(
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES))
                .contains(noiseReduction)) {
            extender.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE, noiseReductionMode);
        }
        CameraView.ProcessingLevel sharpening = getSharpening();
        Integer edgeMode = Camera2Module.processingMode(sharpening);
        if (edgeMode != null && Camera2Module.processingLevels(
                characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES))
                .contains(sharpening)) {
            extender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, edgeMode);
        }
        CameraView.StabilizationMode picked = usableStabilizationMode(cameraInfo);
        if (picked == CameraView.StabilizationMode.OPTICAL
                || picked == CameraView.StabilizationMode.OFF) {
            extender.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    picked == CameraView.StabilizationMode.OPTICAL
                            ? CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                            : CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        }
    }

    /**
     * The mode picked, where this camera has it, or null for the best available, which a lens
     * without the mode picked applies as stabilization turned on.
     */
    @Nullable
    private CameraView.StabilizationMode usableStabilizationMode(@NonNull CameraInfo cameraInfo) {
        CameraView.StabilizationMode picked = getPickedStabilizationMode();
        if (picked == null) {
            return null;
        }
        boolean usable;
        switch (picked) {
            case PREVIEW:
                usable = query(cameraInfo, "preview stabilization",
                        info -> CameraInfoAnswers.previewCapabilities(info)
                                .isStabilizationSupported(), false);
                break;
            case STANDARD:
                usable = query(cameraInfo, "video stabilization",
                        info -> CameraInfoAnswers.videoCapabilities(info)
                                .isStabilizationSupported(), false);
                break;
            case OPTICAL:
                usable = Camera2Module.offersOpticalStabilization(
                        cameraCharacteristics(cameraInfo));
                break;
            default:
                usable = true;
                break;
        }
        return usable ? picked : null;
    }

    /** Whether a picked mode, or the switch turned on, asks for preview stabilization. */
    private boolean wantsPreviewStabilization(@NonNull CameraInfo cameraInfo) {
        CameraView.StabilizationMode picked = usableStabilizationMode(cameraInfo);
        return picked != null ? picked == CameraView.StabilizationMode.PREVIEW
                : isStabilizationEnabled();
    }

    /** Whether a picked mode, or the switch turned on, asks for video stabilization. */
    private boolean wantsVideoStabilization(@NonNull CameraInfo cameraInfo) {
        CameraView.StabilizationMode picked = usableStabilizationMode(cameraInfo);
        return picked != null ? picked == CameraView.StabilizationMode.STANDARD
                : isStabilizationEnabled();
    }

    /** True when the camera can steady either the preview or a recording. */
    @Override public boolean isStabilizationSupported() {
        synchronized (mSnapshotLock) {
            return mSnapshotPreviewStabilizationSupported || mSnapshotVideoStabilizationSupported;
        }
    }


    @Override public void setExposureCompensation(int exposureCompensation) {
        runOnMainThread(() -> setExposureCompensationOnMainThread(exposureCompensation));
    }

    /**
     * Asks the bound camera for an exposure index.
     *
     * <p>The index is reported as accepted once the camera confirms it, which it does through a
     * later capture result. A rebind that lands first cancels the request without the camera
     * having refused anything, so the request is kept in {@link #mRequestedExposureCompensation}
     * and applied again once the next camera is bound. Only a refusal gives it up.</p>
     */
    @MainThread
    private void setExposureCompensationOnMainThread(int exposureCompensation) {
        Camera camera = mActiveCamera;
        if (camera == null) {
            mRequestedExposureCompensation = exposureCompensation;
            super.setExposureCompensation(exposureCompensation);
            return;
        }
        ExposureState exposure = camera.getCameraInfo().getExposureState();
        if (!exposure.isExposureCompensationSupported()) {
            Log.w(TAG, "Ignoring exposure request because the active camera does not support it");
            return;
        }
        Range<Integer> range = exposure.getExposureCompensationRange();
        int clamped = Math.max(range.getLower(), Math.min(exposureCompensation, range.getUpper()));
        mRequestedExposureCompensation = clamped;
        ListenableFuture<Integer> result = camera.getCameraControl().setExposureCompensationIndex(clamped);
        result.addListener(() -> {
            try {
                super.setExposureCompensation(result.get());
            } catch (CancellationException error) {
                // Cancelled rather than refused, so the request stands.
                if (DEBUG) Log.d(TAG, "Exposure request cancelled", error);
            } catch (ExecutionException error) {
                if (error.getCause() instanceof CameraControl.OperationCanceledException) {
                    // A rebind or a newer request, not a refusal, so the request stands.
                    if (DEBUG) Log.d(TAG, "Exposure request cancelled", error.getCause());
                    return;
                }
                Log.w(TAG, "Exposure request failed", error.getCause());
                if (mRequestedExposureCompensation == clamped) {
                    mRequestedExposureCompensation = getExposureCompensation();
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                Log.w(TAG, "Exposure request interrupted", error);
            }
        }, mMainExecutor);
    }

    /** Applies the holds to the bound camera, which binds them again after every bind. */
    @MainThread
    @Override protected void onLocksChanged() {
        applyRequestOptionsOnMainThread();
        applyStandingActionOnMainThread();
    }

    @MainThread
    @Override protected void onMeteringChanged() {
        applyStandingActionOnMainThread();
    }

    /** What a camera that publishes no lock is asked for anyway, as for exposure. */
    @MainThread
    @Override
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    public boolean canLockWhiteBalance() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        try {
            return !Boolean.FALSE.equals(CameraInfoAnswers.camera2(camera.getCameraInfo())
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE));
        } catch (IllegalArgumentException | IllegalStateException | LinkageError error) {
            Log.w(TAG, "Could not tell whether the camera can hold its white balance", error);
            return false;
        }
    }

    /** Every metering but the whole frame needs a camera that takes an exposure point. */
    @MainThread
    @NonNull
    @Override public Set<CameraView.Metering> getSupportedMetering() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return super.getSupportedMetering();
        }
        MeteringPoint middle = new SurfaceOrientedMeteringPointFactory(1f, 1f)
                .createPoint(0.5f, 0.5f);
        FocusMeteringAction action = new FocusMeteringAction.Builder(
                middle, FocusMeteringAction.FLAG_AE).build();
        try {
            if (camera.getCameraInfo().isFocusMeteringSupported(action)) {
                return Collections.unmodifiableSet(EnumSet.allOf(CameraView.Metering.class));
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not tell whether the camera meters a point", error);
        }
        return super.getSupportedMetering();
    }

    /**
     * Applies the holds to a new bind. A camera newly opened, or a lens newly switched to, holds
     * neither exposure nor white balance until it has had a moment to settle, so that a hold keeps
     * a settled exposure rather than its first guess; CameraX says nothing of when they settle. A
     * rebind of the camera already open, for a recording say, holds at once what it had.
     */
    @MainThread
    private void startSettling() {
        mMainHandler.removeCallbacks(mReapplyMetering);
        // A new bind starts without the last one's focus-and-metering action.
        mStandingAction = false;
        mFocusHoldApplied = false;
        if (mSettledFrontFacing == null || mSettledFrontFacing != mFrontFacing) {
            mSettledFrontFacing = mFrontFacing;
            mSettled = false;
            mMainHandler.removeCallbacks(mSettleRunnable);
            mMainHandler.postDelayed(mSettleRunnable, SETTLE_MILLIS);
        }
        if (needsRequestOptions()) {
            applyRequestOptionsOnMainThread();
        }
        applyStandingActionOnMainThread();
    }

    /**
     * Applies what stands between taps: the held focus, at the point last focused on or the
     * middle, and exposure metered as the app chose. CameraX takes both as one focus-and-metering
     * action that does not cancel itself; with neither, the camera goes back to its own.
     */
    @MainThread
    private void applyStandingActionOnMainThread() {
        Camera camera = mActiveCamera;
        Preview preview = mPreview;
        int width = getWidth();
        int height = getHeight();
        if (camera == null || preview == null || width <= 0 || height <= 0) {
            return;
        }
        boolean focus = holdsFocus();
        CameraView.Metering metering = getMetering();
        List<MeteringAreas.Area> areas = metering == CameraView.Metering.MATRIX
                ? Collections.emptyList()
                : MeteringAreas.forMetering(metering, mFocusedArea, 1);
        if (focus == mFocusHoldApplied && areas.equals(mAppliedAreas) && mStandingAction) {
            return;
        }
        mFocusHoldApplied = focus;
        mAppliedAreas = areas;
        if (!focus && areas.isEmpty()) {
            if (mStandingAction) {
                mStandingAction = false;
                camera.getCameraControl().cancelFocusAndMetering();
            }
            return;
        }
        SurfaceOrientedMeteringPointFactory factory = meteringPointFactory(width, height, preview);
        if (factory == null) {
            // Not applied, so the next call applies it.
            mAppliedAreas = null;
            return;
        }
        FocusMeteringAction.Builder builder = null;
        if (focus) {
            Rect at = mFocusedFocusArea != null ? mFocusedFocusArea : new Rect(-50, -50, 50, 50);
            builder = new FocusMeteringAction.Builder(
                    meteringPoint(factory, at, width, height), FocusMeteringAction.FLAG_AF);
        }
        for (MeteringAreas.Area area : areas) {
            MeteringPoint point = meteringPoint(factory, area.rect, width, height);
            if (builder == null) {
                builder = new FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AE);
            } else {
                builder.addPoint(point, FocusMeteringAction.FLAG_AE);
            }
        }
        FocusMeteringAction action = builder.disableAutoCancel().build();
        if (!camera.getCameraInfo().isFocusMeteringSupported(action)) {
            Log.d(TAG, "This camera cannot hold its focus or meter a point");
            return;
        }
        mStandingAction = true;
        camera.getCameraControl().startFocusAndMetering(action);
    }

    /** A point for an area in {@link CameraView#focus}'s coordinates. */
    @NonNull
    private static MeteringPoint meteringPoint(@NonNull SurfaceOrientedMeteringPointFactory factory,
            @NonNull Rect area, int width, int height) {
        return factory.createPoint(CameraXMath.toSurfaceCoordinate(area.centerX(), width),
                CameraXMath.toSurfaceCoordinate(area.centerY(), height),
                CameraXMath.toMeteringSize(area));
    }

    @MainThread
    @Override
    protected void onWhiteBalanceChanged() {
        applyRequestOptionsOnMainThread();
    }

    @MainThread
    @NonNull
    @Override
    public Set<CameraView.WhiteBalance> getSupportedWhiteBalances() {
        CameraCharacteristics characteristics = cameraCharacteristics(mActiveCamera);
        return characteristics == null ? super.getSupportedWhiteBalances()
                : WhiteBalanceRequest.supportedPresets(characteristics);
    }

    @MainThread
    @Override
    public boolean isColorTemperatureSupported() {
        return colorTemperatureRange() != null;
    }

    @MainThread
    @Override
    public int getMinColorTemperature() {
        Range<Integer> range = colorTemperatureRange();
        return range == null ? 0 : range.getLower();
    }

    @MainThread
    @Override
    public int getMaxColorTemperature() {
        Range<Integer> range = colorTemperatureRange();
        return range == null ? 0 : range.getUpper();
    }

    /** The colour temperatures the bound camera balances for, or null where it can't. */
    @MainThread
    @Nullable
    private Range<Integer> colorTemperatureRange() {
        CameraCharacteristics characteristics = cameraCharacteristics(mActiveCamera);
        return characteristics == null ? null
                : WhiteBalanceRequest.colorTemperatureRange(characteristics);
    }

    @MainThread
    @Override
    protected void onFocusDistanceChanged() {
        applyRequestOptionsOnMainThread();
    }

    /**
     * Whether the bound camera can be told a focus distance: it can turn autofocus off, and its
     * lens moves.
     */
    @MainThread
    @Override
    public boolean isManualFocusSupported() {
        CameraCharacteristics characteristics = cameraCharacteristics(mActiveCamera);
        if (characteristics == null) {
            return false;
        }
        int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        boolean canTurnOff = false;
        if (modes != null) {
            for (int mode : modes) {
                canTurnOff |= mode == CameraMetadata.CONTROL_AF_MODE_OFF;
            }
        }
        return canTurnOff && minimumFocusDistance(characteristics) > 0;
    }

    @MainThread
    @Override
    public float getMinimumFocusDistance() {
        CameraCharacteristics characteristics = cameraCharacteristics(mActiveCamera);
        return characteristics == null ? 0f : minimumFocusDistance(characteristics);
    }

    @MainThread
    @Override
    public boolean isFocusDistanceCalibrated() {
        CameraCharacteristics characteristics = cameraCharacteristics(mActiveCamera);
        if (characteristics == null) {
            return false;
        }
        Integer calibration = characteristics.get(
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION);
        return calibration != null && calibration
                != CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED;
    }

    /** A camera's closest focus, in diopters, or 0 for a fixed focus. */
    private static float minimumFocusDistance(@NonNull CameraCharacteristics characteristics) {
        Float closest = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        return closest == null ? 0f : closest;
    }

    /**
     * Whether a bind needs request options of the app's: a hold, a white balance, an exposure, or
     * a focus distance.
     */
    @MainThread
    private boolean needsRequestOptions() {
        return holdsAutoExposure() || holdsAutoWhiteBalance() || isExposureManual()
                || getWhiteBalance() != CameraView.WhiteBalance.AUTO
                || getColorTemperature() != CameraView.COLOR_TEMPERATURE_AUTO
                || isFocusManual();
    }

    @MainThread
    @OptIn(markerClass = ExperimentalZeroShutterLag.class)
    @Override protected void onManualExposureChanged() {
        ImageCapture imageCapture = mImageCapture;
        if (isExposureManual() && imageCapture != null
                && imageCapture.getCaptureMode() == ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG) {
            // A still taken from kept frames would have the preview's exposure, so the still is
            // bound again to be taken anew. Only entering a manual exposure costs this.
            rebindConfiguration();
            return;
        }
        applyRequestOptionsOnMainThread();
    }

    /** MANUAL_SENSOR is what takes an ISO, an exposure time and a frame duration of the app's. */
    @MainThread
    @Override public boolean isManualExposureSupported() {
        int[] capabilities = characteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (capabilities != null) {
            for (int capability : capabilities) {
                if (capability == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) {
                    return true;
                }
            }
        }
        return false;
    }

    @MainThread
    @Override public int getMinIso() {
        Range<Integer> range = isoRange();
        return range == null ? 0 : range.getLower();
    }

    @MainThread
    @Override public int getMaxIso() {
        Range<Integer> range = isoRange();
        return range == null ? 0 : range.getUpper();
    }

    @MainThread
    @Override public long getMinExposureTimeNanos() {
        Range<Long> range = exposureTimeRange();
        return range == null ? 0 : range.getLower();
    }

    @MainThread
    @Override public long getMaxExposureTimeNanos() {
        Range<Long> range = exposureTimeRange();
        // A picture takes the whole of it: the options are swapped for its own while it is taken.
        return range == null ? 0 : range.getUpper();
    }

    @Nullable
    private Range<Integer> isoRange() {
        return isManualExposureSupported()
                ? characteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) : null;
    }

    @Nullable
    private Range<Long> exposureTimeRange() {
        return isManualExposureSupported()
                ? characteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) : null;
    }

    /** One of the bound camera's camera2 characteristics, or null. */
    @Nullable
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private <T> T characteristic(@NonNull CameraCharacteristics.Key<T> key) {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return null;
        }
        try {
            return CameraInfoAnswers.camera2(camera.getCameraInfo()).getCameraCharacteristic(key);
        } catch (IllegalArgumentException | IllegalStateException | LinkageError error) {
            return null;
        }
    }

    /** The ISO and exposure time to ask for, held to a preview frame, or null for the camera's. */
    @Nullable
    private ManualExposure manualExposure() {
        ManualExposure exposure = stillExposure();
        Range<Integer> isos = isoRange();
        return exposure == null || isos == null
                ? null : exposure.withinFrame(PREVIEW_FRAME_NANOS, isos.getUpper());
    }

    /** The ISO and exposure time a picture takes, as long as asked, or null for the camera's. */
    @Nullable
    private ManualExposure stillExposure() {
        Range<Integer> isos = isoRange();
        Range<Long> times = exposureTimeRange();
        if (!isExposureManual() || isos == null || times == null) {
            return null;
        }
        float compensation = getExposureCompensation() * getExposureCompensationStep();
        return ManualExposure.of(getIso(), getExposureTimeNanos(),
                mMeteredIso, mMeteredTimeNanos, compensation, isos.getLower(), isos.getUpper(),
                times.getLower(), times.getUpper());
    }

    /**
     * The exposure a picture needs the bind's options swapped for, or null where the preview's
     * already are the picture's. CameraX gives every request of a bind one set of options, so a
     * picture longer than a preview frame takes options of its own while it is taken.
     */
    @Nullable
    @VisibleForTesting
    ManualExposure longStillExposure() {
        ManualExposure exposure = stillExposure();
        return exposure != null && exposure.exposureTimeNanos > PREVIEW_FRAME_NANOS
                ? exposure : null;
    }

    /**
     * Holds or frees auto-exposure and auto white balance on the bound camera, balances white as
     * the app asked, exposes as it asked, held to a preview frame, and focuses where it asked.
     * CameraX has none of these of its own, so they go through Camera2 interop as request
     * options, which CameraX adds to every request; a rebind applies them again.
     */
    @MainThread
    private void applyRequestOptionsOnMainThread() {
        // A lock or a white balance changed while a long picture is taken keeps the picture's
        // exposure, which the preview's replaces once the picture settles.
        ManualExposure longExposure = mLongExposureApplied ? longStillExposure() : null;
        applyRequestOptions(longExposure != null ? longExposure : manualExposure());
    }

    /**
     * Sets the bind's request options: the lock, the white balance, a focus distance, and an
     * exposure of the app's where there is one. Returns what says when they reach the camera, or
     * null where no camera is bound.
     */
    @MainThread
    @Nullable
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private ListenableFuture<Void> applyRequestOptions(@Nullable ManualExposure exposure) {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return null;
        }
        // Each is held only once the bound camera has had its moment to settle.
        boolean exposureHeld = holdsAutoExposure() && mSettled;
        boolean whiteBalanceHeld = holdsAutoWhiteBalance() && mSettled;
        boolean locked = exposureHeld || whiteBalanceHeld;
        CaptureRequestOptions.Builder builder = new CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, exposureHeld)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, whiteBalanceHeld);
        CameraCharacteristics characteristics = cameraCharacteristics(camera);
        WhiteBalanceRequest whiteBalance = characteristics == null ? null
                : WhiteBalanceRequest.of(characteristics, getWhiteBalance(),
                        getColorTemperature(), getColorTint());
        if (whiteBalance != null) {
            applyWhiteBalance(builder, whiteBalance);
        }
        boolean manualFocus = isFocusManual();
        if (manualFocus) {
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_OFF)
                    .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE,
                            Math.min(getFocusDistance(), getMinimumFocusDistance()));
        }
        if (exposure != null) {
            // Every request of the bind, a picture's too: CameraX takes one set of options.
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                            CaptureRequest.CONTROL_AE_MODE_OFF)
                    .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, exposure.iso)
                    .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME,
                            exposure.exposureTimeNanos)
                    .setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION,
                            Math.max(exposure.exposureTimeNanos, THIRTIETH_NANOS));
        }
        CaptureRequestOptions options = builder.build();
        try {
            // Set rather than added, so that options the app has let go of go too.
            ListenableFuture<Void> result = Camera2CameraControl.from(camera.getCameraControl())
                    .setCaptureRequestOptions(options);
            result.addListener(() -> {
                try {
                    result.get();
                    Log.i(TAG, (locked ? "The camera holds its exposure and white balance"
                            : "The camera's exposure and white balance run again")
                            + (whiteBalance == null ? "" : ", balancing white as asked")
                            + (manualFocus ? ", focused by hand" : ""));
                } catch (CancellationException | ExecutionException error) {
                    // A rebind cancels it, and applies it again once bound.
                    if (DEBUG) Log.d(TAG, "Request options not applied", error);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }, mMainExecutor);
            return result;
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "This camera refused the request options", error);
            return null;
        }
    }

    /** Puts a white balance into the options every request of the bind carries. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static void applyWhiteBalance(@NonNull CaptureRequestOptions.Builder builder,
            @NonNull WhiteBalanceRequest request) {
        builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, request.awbMode);
        if (request.colorCorrectionMode != null) {
            builder.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE,
                    request.colorCorrectionMode);
        }
        if (request.gains != null) {
            builder.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS, request.gains);
        }
        if (request.transform != null) {
            builder.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                    request.transform);
        }
        if (Build.VERSION.SDK_INT >= 36) {
            applyColorTemperature(builder, request);
        }
    }

    @RequiresApi(36)
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static void applyColorTemperature(@NonNull CaptureRequestOptions.Builder builder,
            @NonNull WhiteBalanceRequest request) {
        if (request.colorTemperature != null) {
            builder.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE,
                    request.colorTemperature);
        }
        if (request.colorTint != null) {
            builder.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_COLOR_TINT,
                    request.colorTint);
        }
    }

    /** Whether the bound camera can hold its exposure, as its camera2 characteristics say. */
    @MainThread
    @Override
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    public boolean canLockExposure() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        try {
            return !Boolean.FALSE.equals(CameraInfoAnswers.camera2(camera.getCameraInfo())
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE));
        } catch (IllegalArgumentException | IllegalStateException | LinkageError error) {
            Log.w(TAG, "Could not tell whether the camera can hold its exposure", error);
            return false;
        }
    }

    @Override public int getMinExposureCompensation() {
        synchronized (mSnapshotLock) {
            return mSnapshotMinExposure;
        }
    }

    @Override public int getMaxExposureCompensation() {
        synchronized (mSnapshotLock) {
            return mSnapshotMaxExposure;
        }
    }

    @Override public float getExposureCompensationStep() {
        synchronized (mSnapshotLock) {
            return mSnapshotExposureStep;
        }
    }

    @Override public boolean isExposureCompensationSupported() {
        synchronized (mSnapshotLock) {
            return mSnapshotExposureSupported;
        }
    }

    @Override public void setTorchEnabled(boolean enabled) {
        runOnMainThread(() -> setTorchEnabledOnMainThread(enabled));
    }

    private void setTorchEnabledOnMainThread(boolean enabled) {
        Camera camera = mActiveCamera;
        if (enabled && camera != null && !camera.getCameraInfo().hasFlashUnit()) {
            Log.w(TAG, "Ignoring torch request because the active camera has no flash unit");
            return;
        }
        if (enabled && isLowLightBoostEnabled()) {
            super.setLowLightBoostEnabled(false);
            if (camera != null && camera.getCameraInfo().isLowLightBoostSupported()) {
                camera.getCameraControl().enableLowLightBoostAsync(false);
            }
        }
        super.setTorchEnabled(enabled);
        if (camera == null || (enabled && isPhotoModeOn())) return;
        ListenableFuture<Void> result = camera.getCameraControl().enableTorch(enabled);
        reportControlFailure("Torch", result);
    }

    @Override public void setLowLightBoostEnabled(boolean enabled) {
        runOnMainThread(() -> setLowLightBoostEnabledOnMainThread(enabled));
    }

    private void setLowLightBoostEnabledOnMainThread(boolean enabled) {
        Camera camera = mActiveCamera;
        if (enabled && getDynamicRange() == CameraView.DynamicRange.HDR) {
            Log.w(TAG, "Ignoring low-light boost because HDR is enabled");
            return;
        }
        if (enabled && camera != null && !camera.getCameraInfo().isLowLightBoostSupported()) {
            Log.w(TAG, "Ignoring low-light boost because the active camera does not support it");
            return;
        }
        if (enabled && isTorchEnabled()) {
            super.setTorchEnabled(false);
            if (camera != null) camera.getCameraControl().enableTorch(false);
        }
        super.setLowLightBoostEnabled(enabled);
        if (camera == null || !camera.getCameraInfo().isLowLightBoostSupported()
                || (enabled && isPhotoModeOn())) {
            return;
        }
        ListenableFuture<Void> result = camera.getCameraControl().enableLowLightBoostAsync(enabled);
        reportControlFailure("Low-light boost", result);
    }

    @Override public boolean isLowLightBoostSupported() {
        synchronized (mSnapshotLock) {
            return mSnapshotLowLightBoostSupported;
        }
    }

    private void reportControlFailure(@NonNull String name, @NonNull ListenableFuture<?> result) {
        result.addListener(() -> {
            try {
                result.get();
            } catch (ExecutionException error) {
                Log.w(TAG, name + " request failed", error.getCause());
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                Log.w(TAG, name + " request interrupted", error);
            }
        }, mMainExecutor);
    }

    private void rebindConfiguration() {
        runOnMainThread(() -> {
            if (mOpenRequested && !isRecordingUnderWay() && !mPaused && isHostActive()) {
                reconcileUseCases(true);
            }
        });
    }

    @Override public void setMaxVideoDuration(long duration) {
        super.setMaxVideoDuration(duration);
        runOnMainThread(() -> {
            if (isRecordingUnderWay()) scheduleDurationStop(mVideoOperationId);
        });
    }

    @Override public void setQuality(CameraView.Quality quality) {
        // Unchanged, a rebind would only stall the preview.
        if (quality == getQuality()) return;
        super.setQuality(quality);
        runOnMainThread(() -> {
            if (mOpenRequested && !isRecordingUnderWay() && !mPaused) reconcileUseCases(true);
        });
    }

    @Override public void setAspectRatio(@NonNull CameraView.AspectRatio aspectRatio) {
        // Unchanged, a rebind would only stall the preview.
        if (aspectRatio == getAspectRatio()) return;
        super.setAspectRatio(aspectRatio);
        // Decided a message later, so a resize the app asks for right after the ratio, to shape
        // its viewfinder to it, is pending by then and binds the ratio when it settles.
        mMainHandler.post(() -> {
            if (!mOpenRequested || isRecordingUnderWay() || mPaused) return;
            if (getView().isLayoutRequested() || getWidth() != mLastWidth
                    || getHeight() != mLastHeight) {
                mRatioPending = true;
                // A request need not change the bounds. In that case the view never calls
                // onLayoutSettled, so allow a traversal and then check the bounds again.
                mMainHandler.removeCallbacks(mRatioFallback);
                mMainHandler.postDelayed(mRatioFallback, RATIO_FALLBACK_MILLIS);
                return;
            }
            reconcileUseCases(true);
        });
    }

    @Override public void setMatchPreviewAspectRatio(boolean enabled) {
        // Unchanged, a rebind would only stall the preview.
        if (enabled == isMatchPreviewAspectRatioEnabled()) return;
        super.setMatchPreviewAspectRatio(enabled);
        runOnMainThread(() -> {
            if (mOpenRequested && !isRecordingUnderWay() && !mPaused) reconcileUseCases(true);
        });
    }

    /**
     * Marks the backend paused without stopping the camera, which is as far as CameraX goes.
     *
     * <p>Camera2 stops its repeating request here, so the preview freezes while the still-capture
     * surface stays configured. CameraX has no public equivalent: the only lever is unbinding the
     * use cases, and that cannot be used here. CameraView calls pause() immediately before
     * takePicture() when confirmation is enabled, so unbinding would drop the ImageCapture the
     * capture is about to use, and it calls pause() before stopRecording(), where unbinding would
     * destroy a recording that has not finalized.</p>
     *
     * <p>Nothing visible depends on it, because the confirmation preview is drawn over the
     * TextureView either way. The cost is power: the camera keeps streaming while the user looks
     * at a captured frame, where Camera2's would have stopped. Closing that gap needs CameraX to
     * expose something narrower than unbind.</p>
     */
    @Override public void pause() {
        runOnMainThread(() -> {
            mPaused = true;
            publishSnapshot();
        });
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override public void resume() {
        runOnMainThread(() -> {
            if (!mPaused) return;
            mPaused = false;
            updateBackendLifecycle();
            publishSnapshot();
        });
    }

    @Override public boolean isPaused() {
        synchronized (mSnapshotLock) {
            return mSnapshotPaused;
        }
    }

    @Override protected boolean startBarcodeScanner(
            CameraView.BarcodeDetectorListener listener,
            @Barcode.Format int format,
            @Barcode.Format int... formats) {
        if (listener == null) throw new NullPointerException("listener cannot be null");
        CameraXBarcodeAnalyzer analyzer;
        try {
            analyzer = new CameraXBarcodeAnalyzer(listener, mMainExecutor, format, formats);
        } catch (RuntimeException | LinkageError error) {
            // ML Kit is initialized by a manifest provider and its detector is delivered by Play
            // services, so building the client can fail on a device that has neither. Reporting it
            // here lets CameraView fall back to the shared scanner; the client used to be built
            // inside the posted task below, where the same failure took the whole app down.
            Log.w(TAG, "CameraX cannot scan barcodes on this device", error);
            return false;
        }
        runOnMainThread(() -> startBarcodeScannerOnMainThread(analyzer));
        return true;
    }

    private void startBarcodeScannerOnMainThread(@NonNull CameraXBarcodeAnalyzer analyzer) {
        startFrameAnalyzerOnMainThread(analyzer, "Barcode");
    }

    @Override protected boolean startTextRecognizer(
            CameraView.TextRecognitionListener listener, @TextRecognizer.Script int script) {
        if (listener == null) throw new NullPointerException("listener cannot be null");
        CameraXTextAnalyzer analyzer;
        try {
            analyzer = new CameraXTextAnalyzer(listener, mMainExecutor, getView(), script);
        } catch (RuntimeException | LinkageError error) {
            // ML Kit never initialised throws here, as the barcode client's build does, so it is
            // reported now rather than in the posted task. The client itself is built off the
            // main thread.
            Log.w(TAG, "CameraX cannot recognise text on this device", error);
            return false;
        }
        runOnMainThread(() -> startFrameAnalyzerOnMainThread(analyzer, "Text"));
        return true;
    }

    @Override protected void stopTextRecognizer() {
        runOnMainThread(this::stopBarcodeScannerOnMainThread);
    }

    /**
     * Takes the analysis slot, which there is only one of.
     *
     * @param what names the thread, so a stack trace says which model is holding it
     */
    private void startFrameAnalyzerOnMainThread(@NonNull CameraXFrameAnalyzer analyzer,
            @NonNull String what) {
        if (mFrameAnalyzer != null) {
            Log.w(TAG, "CameraX frame analysis is already active");
            analyzer.close();
            return;
        }
        mAnalysisExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "CameraView-" + what + "Analysis");
            thread.setDaemon(true);
            return thread;
        });
        mFrameAnalyzer = analyzer;
        if (mOpenRequested && !isRecordingUnderWay() && !mPaused && isHostActive()) {
            reconcileUseCases(true);
        }
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override protected boolean startBlurSegmentation(
            @NonNull CameraView.SegmentationListener listener) {
        return startSegmentation(listener);
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override protected boolean startSegmentation(CameraView.SegmentationListener listener) {
        if (listener == null) throw new NullPointerException("listener cannot be null");
        CameraXSegmentationAnalyzer analyzer;
        try {
            analyzer = new CameraXSegmentationAnalyzer(listener, mMainExecutor);
        } catch (RuntimeException | LinkageError error) {
            // The model ships inside the app, so what fails here is ML Kit, which builds the
            // client from components it registers as the app starts: it was never initialised,
            // or a minifier dropped the components. That is the app's setup, not the device, and
            // the log says so. Reported rather than thrown, for the same reason the barcode
            // client is: a camera library may not take an app down because a vision dependency
            // is missing.
            Log.w(TAG, SegmentationAnalyzer.UNAVAILABLE, error);
            return false;
        }
        runOnMainThread(() -> startFrameAnalyzerOnMainThread(analyzer, "Segmentation"));
        return true;
    }

    @Override protected void stopSegmentation() {
        runOnMainThread(this::stopBarcodeScannerOnMainThread);
    }

    /**
     * The tracker faces are found for, kept to hand frames to again when the camera reopens,
     * until {@link #stopFaceTracking}; or null. Main thread only.
     */
    @Nullable
    private FaceTracker mFaceTracker;

    /** Finds faces in the analysis use case's frames, which is the one slot a model can take. */
    @RequiresPermission(Manifest.permission.CAMERA)
    @Override protected boolean startFaceTracking(@NonNull FaceTracker tracker) {
        runOnMainThread(() -> {
            mFaceTracker = tracker;
            startFrameAnalyzerOnMainThread(new CameraXFaceAnalyzer(tracker), "Face");
        });
        return true;
    }

    @Override protected void stopFaceTracking() {
        runOnMainThread(() -> {
            mFaceTracker = null;
            stopBarcodeScannerOnMainThread();
        });
    }

    @Override protected void stopBarcodeScanner() {
        runOnMainThread(this::stopBarcodeScannerOnMainThread);
    }

    private void stopBarcodeScannerOnMainThread() {
        releaseBarcodeAnalysisResources();
        if (mOpenRequested && !isRecordingUnderWay() && !mPaused && isHostActive()) {
            reconcileUseCases(false);
        }
    }

    private void releaseBarcodeAnalysisResources() {
        // Analysis stays bound through a recording, which cannot be rebound until it ends, so
        // its frames stop here rather than reaching an executor that is shut down.
        ImageAnalysis analysis = mImageAnalysis;
        if (analysis != null) analysis.clearAnalyzer();
        CameraXFrameAnalyzer analyzer = mFrameAnalyzer;
        mFrameAnalyzer = null;
        if (analyzer != null) analyzer.close();
        ExecutorService executor = mAnalysisExecutor;
        mAnalysisExecutor = null;
        if (executor != null) executor.shutdownNow();
    }

    @Override public void takePicture(File file) {
        if (file == null) throw new NullPointerException("file cannot be null");
        runOnMainThread(() -> takePictureOnMainThread(file));
    }

    /**
     * Whether a picture may be taken now. A recording does not stand in the way: the still output
     * bound beside it is the one a snapshot uses, and it is bound exactly when
     * {@link #isSnapshotWhileRecordingSupported} says so.
     */
    @AnyThread
    @VisibleForTesting
    static boolean acceptsPicture(boolean open, boolean hasStillOutput, boolean picturePending,
            boolean recording, boolean snapshotWhileRecording) {
        return open && hasStillOutput && !picturePending
                && (!recording || snapshotWhileRecording);
    }

    private void takePictureOnMainThread(@NonNull File file) {
        ImageCapture imageCapture = mImageCapture;
        if (!acceptsPicture(mOpenRequested, imageCapture != null, isCapturing(),
                isRecording(), mSnapshotWhileRecording)) {
            Log.w(TAG, "Cannot take a picture in the current CameraX state: " + mState);
            onImageFailed(pictureRefusal(mOpenRequested, imageCapture != null, isCapturing()));
            return;
        }
        boolean raw = writesRaw(getPictureFormat());
        if (raw && !writesRaw(imageCapture)) {
            // The format changed to one this camera cannot write, as a lens switch can leave it,
            // or frames are drawn, which makes the still a JPEG. A caller who asked for a DNG and
            // quietly got a JPEG would have no way to tell.
            Log.w(TAG, "The bound camera cannot capture " + getPictureFormat());
            onImageFailed(new CameraError.UnsupportedFeature(
                    "The bound camera cannot capture " + getPictureFormat()));
            return;
        }
        long operationId = ++mImageOperationId;
        mPendingImageFile = file;
        mPendingImageExposed = false;
        ManualExposure longExposure = longStillExposure();
        scheduleImageTimeout(operationId, IMAGE_CAPTURE_TIMEOUT_MILLIS + (longExposure == null
                ? 0 : TimeUnit.NANOSECONDS.toMillis(longExposure.exposureTimeNanos)));
        ListenableFuture<Void> swapped =
                longExposure == null ? null : applyRequestOptions(longExposure);
        if (swapped == null) {
            issuePicture(imageCapture, file, operationId, raw);
            return;
        }
        // The picture waits for its own exposure to reach the camera, and the preview's comes back
        // once it settles. Meanwhile the preview runs at the picture's exposure.
        mLongExposureApplied = true;
        long swapStarted = SystemClock.elapsedRealtime();
        swapped.addListener(() -> {
            if (operationId != mImageOperationId || mPendingImageFile != file) return;
            Log.i(TAG, "A " + TimeUnit.NANOSECONDS.toMillis(longExposure.exposureTimeNanos)
                    + " ms exposure reached the camera in "
                    + (SystemClock.elapsedRealtime() - swapStarted) + " ms");
            issuePicture(imageCapture, file, operationId, raw);
        }, mMainExecutor);
    }

    /** Asks CameraX for a picture once its exposure is in place. */
    private void issuePicture(@NonNull ImageCapture imageCapture, @NonNull File file,
            long operationId, boolean raw) {
        if (raw) {
            takeRawPicture(imageCapture, file, operationId);
            return;
        }
        FrameEffect effect = mFrameEffect;
        if (effect != null) {
            takeDrawnPicture(imageCapture, effect, file, operationId);
            return;
        }
        Location location = getLocation();
        ExifCaptureParameters exifParameters = exifCaptureParameters();
        imageCapture.takePicture(outputOptions(file, location), mMainExecutor,
                new ImageCapture.OnImageSavedCallback() {
            @Override public void onCaptureStarted() {
                if (operationId == mImageOperationId) mPendingImageExposed = true;
                onShutter();
            }
            @Override public void onImageSaved(@NonNull ImageCapture.OutputFileResults results) {
                if (!completePendingImage(operationId)) return;
                finishExif(file, location, exifParameters,
                        () -> showImageConfirmation(file));
            }
            @Override public void onError(@NonNull ImageCaptureException error) {
                if (!completePendingImage(operationId)) return;
                Log.w(TAG, "Image capture failed", error);
                onImageFailed(fromImageCapture(error, file));
            }
        });
    }

    /**
     * Why a picture the camera will not take now is refused: a camera not open, or not bound yet,
     * is not open to it; one taking another picture is busy with the app's own capture; and one
     * that is recording cannot take a picture beside it.
     */
    @NonNull
    private CameraError pictureRefusal(boolean open, boolean hasStillOutput,
            boolean picturePending) {
        if (!open || !hasStillOutput) {
            return notOpenError("The camera is not open for a picture");
        }
        if (picturePending) {
            return new CameraError.Cancelled("Another picture is being taken");
        }
        return new CameraError.UnsupportedFeature(
                "This camera cannot take a picture while it records");
    }

    /** The error for a picture CameraX failed, read from its error code and cause. */
    @VisibleForTesting
    @NonNull
    static CameraError fromImageCapture(@NonNull ImageCaptureException error,
            @Nullable File file) {
        switch (error.getImageCaptureError()) {
            case ImageCapture.ERROR_FILE_IO:
                return CameraErrors.writeFailed("Could not write the picture", file, error);
            case ImageCapture.ERROR_CAMERA_CLOSED:
                return new CameraError.Cancelled(
                        "The camera closed before the picture was taken", error);
            case ImageCapture.ERROR_INVALID_CAMERA:
                return new CameraError.CameraDisconnected("The bound camera is gone", error);
            default:
                return CameraErrors.fromThrowable("The camera failed the picture", error);
        }
    }

    /**
     * Where a picture is written, tagged with where it was taken and flipped as the preview is.
     * Shared by a single picture and every picture of a burst, so the two are written alike.
     */
    @NonNull private ImageCapture.OutputFileOptions outputOptions(
            @NonNull File file, @Nullable Location location) {
        ImageCapture.Metadata metadata = new ImageCapture.Metadata();
        metadata.setLocation(location);
        metadata.setReversedHorizontal(mFrontFacing);
        return new ImageCapture.OutputFileOptions.Builder(file).setMetadata(metadata).build();
    }

    /** Whether a picture or a burst is in flight, which a rebind would abort. */
    private boolean isCapturing() {
        return mPendingImageFile != null || mBurst != null;
    }

    @Override protected void startBurst(@NonNull Burst burst) {
        runOnMainThread(() -> startBurstOnMainThread(burst));
    }

    /**
     * Hands CameraX a few pictures at a time, and another as each is saved. Its own queue takes
     * them back to back, each written and tagged as a single picture is. While frames are drawn,
     * each picture is drawn and written as a single one is before the next is asked for. The
     * flash is off for the burst, and comes back once the last is saved.
     */
    private void startBurstOnMainThread(@NonNull Burst burst) {
        ImageCapture imageCapture = mImageCapture;
        if (!mOpenRequested || mPaused || imageCapture == null || isRecording() || isCapturing()) {
            Log.w(TAG, "Cannot take a burst in the current CameraX state: " + mState);
            burst.end();
            return;
        }
        mBurst = burst;
        imageCapture.setFlashMode(ImageCapture.FLASH_MODE_OFF);
        burst.whenFinished(() -> {
            if (mBurst != burst) return;
            mBurst = null;
            // A picture abandoned without a result would otherwise be matched to a later one's.
            synchronized (mBurstPicturesAwaitingResults) {
                mBurstPicturesAwaitingResults.clear();
            }
            imageCapture.setFlashMode(getFlashMode());
            // Posted, because the burst finishes from inside a CameraX callback.
            mMainHandler.post(this::rebindForSettledSize);
        });
        int inFlight = mFrameEffect == null ? BURST_PICTURES_IN_FLIGHT : 1;
        for (int i = 0; i < inFlight; i++) {
            requestBurstPicture(burst, imageCapture);
        }
    }

    /**
     * Asks for the burst's next picture, unless it has all it is going to take. Its Exif is
     * finished on the burst's own thread, so the pictures reach the app in the order taken.
     */
    private void requestBurstPicture(@NonNull Burst burst, @NonNull ImageCapture imageCapture) {
        File file = burst.nextFile();
        if (file == null) return;
        awaitBurstPictureResult(file);
        ExifCaptureParameters exifParameters =
                exifCaptureParameters().setFlash(CameraView.Flash.OFF, hasFlash());
        FrameEffect effect = mFrameEffect;
        if (effect != null) {
            requestDrawnBurstPicture(burst, imageCapture, effect, file, exifParameters);
            return;
        }
        Location location = getLocation();
        imageCapture.takePicture(outputOptions(file, location), mMainExecutor,
                new ImageCapture.OnImageSavedCallback() {
            @Override public void onCaptureStarted() {
                onBurstShutter();
            }
            @Override public void onImageSaved(@NonNull ImageCapture.OutputFileResults results) {
                requestBurstPicture(burst, imageCapture);
                finishExif(file, location, exifParameters, burst.getExecutor(),
                        () -> burst.onPictureTaken(file));
            }
            @Override public void onError(@NonNull ImageCaptureException error) {
                Log.w(TAG, "Burst capture failed", error);
                burst.onPictureFailed(file);
            }
        });
    }

    /**
     * Asks for a burst picture drawn as {@link #takeDrawnPicture} draws a single one, and for the
     * next once it is written. Waiting for the write rather than the capture keeps one full-size
     * drawing in memory, not a queue of them, and the pictures in order.
     */
    @MainThread
    private void requestDrawnBurstPicture(@NonNull Burst burst,
            @NonNull ImageCapture imageCapture, @NonNull FrameEffect effect, @NonNull File file,
            @NonNull ExifCaptureParameters exifParameters) {
        boolean mirrored = mFrontFacing;
        int quality = stillJpegQuality();
        imageCapture.takePicture(mMainExecutor, new ImageCapture.OnImageCapturedCallback() {
            @Override public void onCaptureStarted() {
                onBurstShutter();
            }

            @Override public void onCaptureSuccess(@NonNull ImageProxy image) {
                DrawnStill still;
                try {
                    still = new DrawnStill(getContext(), image, mirrored, effect, file, quality,
                            exifParameters, getLocation(),
                            written -> mMainHandler.post(() -> onDrawnBurstPictureWritten(
                                    burst, file, written,
                                    () -> requestBurstPicture(burst, imageCapture))));
                } catch (RuntimeException | OutOfMemoryError error) {
                    Log.e(TAG, "Failed to copy the burst picture to draw", error);
                    burst.onPictureFailed(file);
                    return;
                }
                burst.getExecutor().execute(still);
            }

            @Override public void onError(@NonNull ImageCaptureException error) {
                Log.w(TAG, "Burst capture failed", error);
                burst.onPictureFailed(file);
            }
        });
    }

    /**
     * Reports a drawn burst picture, and asks for the next only once it is on disk. A picture that
     * could not be drawn or written ends the burst, as a failed capture does.
     */
    @MainThread
    @VisibleForTesting
    static void onDrawnBurstPictureWritten(@NonNull Burst burst, @NonNull File file,
            boolean written, @NonNull Runnable requestNext) {
        if (!written) {
            burst.onPictureFailed(file);
            return;
        }
        burst.onPictureTaken(file);
        requestNext.run();
    }

    /**
     * Takes a RAW or RAW_JPEG picture in memory and writes it ourselves.
     *
     * <p>CameraX's own file writer cannot be trusted with a DNG. It sizes the RAW stream from the
     * resolution selector without regard to the sensor, and DngCreator answers a frame of the
     * wrong size with an AssertionError that its writer does not catch, on a thread of CameraX's
     * where it ends the process. It also describes every DNG after the first with the first
     * capture's result. So the frames come back in memory, are paired with their own results, and
     * go through the same writer the camera2 backend uses. They are copied out as they arrive,
     * because CameraX frees an image's buffer when the camera closes, open or not.</p>
     *
     * <p>The capture is over, as far as the camera is concerned, once every image has been handed
     * to a writer. Closing the camera after that lets the writes finish, and the caller hears from
     * the writers.</p>
     */
    private void takeRawPicture(
            @NonNull ImageCapture imageCapture, @NonNull File file, long operationId) {
        boolean jpeg = getPictureFormat() == CameraView.PictureFormat.RAW_JPEG;
        // RAW writes only the DNG, so it takes the file it was given whatever it is called.
        File dng = jpeg ? DngWriter.dngBeside(file) : file;
        List<File> files = new ArrayList<>(2);
        if (jpeg) files.add(file);
        files.add(dng);
        PendingPicture picture = new PendingPicture(file, files, new PendingPicture.Callback() {
            @Override public void onSaved(@NonNull File saved) {
                showImageConfirmation(saved, files);
            }

            @Override public void onFailed(@NonNull CameraError error) {
                onImageFailed(error);
            }
        });
        CameraCharacteristics characteristics = cameraCharacteristics(mActiveCamera);
        if (characteristics == null) {
            Log.w(TAG, "The bound camera cannot describe itself to DngCreator");
            completePendingImage(operationId);
            picture.fail(new CameraError.UnsupportedFeature(
                    "The bound camera cannot describe itself to DngCreator"));
            return;
        }
        // Anything still waiting belongs to a capture that was abandoned.
        mRawPairer.clear();
        RawCapture capture = new RawCapture(operationId, jpeg ? file : null, dng, picture,
                characteristics, mFrontFacing, exifCaptureParameters());
        mRawCapture = capture;
        int quality = getPictureQuality();
        imageCapture.takePicture(mMainExecutor, new ImageCapture.OnImageCapturedCallback() {
            @Override public void onCaptureStarted() {
                if (mRawCapture != capture) return;
                if (operationId == mImageOperationId) mPendingImageExposed = true;
                onShutter();
            }

            @Override public void onCaptureSuccess(@NonNull ImageProxy image) {
                if (mRawCapture != capture) {
                    image.close();
                    return;
                }
                if (image.getFormat() != ImageFormat.RAW_SENSOR) {
                    saveJpeg(capture, image, quality);
                    return;
                }
                CopiedFrame frame;
                try {
                    frame = CopiedFrame.copyOf(image);
                    capture.rotation = image.getImageInfo().getRotationDegrees();
                } catch (RuntimeException | OutOfMemoryError error) {
                    Log.e(TAG, "Failed to copy the raw frame", error);
                    capture.dngDelivered = true;
                    capture.picture.onWritten(capture.dng,
                            CameraErrors.fromThrowable("Could not copy the raw frame", error));
                    onRawImageDelivered(capture);
                    return;
                } finally {
                    image.close();
                }
                RawCapturePairer.Pairing<TotalCaptureResult> pairing = mRawPairer.offerFrame(frame);
                if (pairing != null) writeDng(pairing);
            }

            @Override public void onError(@NonNull ImageCaptureException error) {
                if (mRawCapture != capture) return;
                Log.w(TAG, "Image capture failed", error);
                abandonRawCapture(fromImageCapture(error, dng));
                completePendingImage(operationId);
            }
        });
    }

    /**
     * Takes a picture at the camera's still resolution and draws it through the renderer, as
     * Camera2 does. The effect is bound to the preview and the recording only, since CameraX
     * would otherwise draw the still from the stream they share, at the preview's resolution.
     */
    @MainThread
    private void takeDrawnPicture(@NonNull ImageCapture imageCapture,
            @NonNull FrameEffect effect, @NonNull File file, long operationId) {
        boolean mirrored = mFrontFacing;
        int quality = stillJpegQuality();
        ExifCaptureParameters exifParameters = exifCaptureParameters();
        imageCapture.takePicture(mMainExecutor, new ImageCapture.OnImageCapturedCallback() {
            @Override public void onCaptureStarted() {
                if (operationId != mImageOperationId) return;
                mPendingImageExposed = true;
                onShutter();
            }

            @Override public void onCaptureSuccess(@NonNull ImageProxy image) {
                if (operationId != mImageOperationId || mPendingImageFile == null) {
                    image.close();
                    return;
                }
                DrawnStill still;
                try {
                    // Read now rather than on the writer's thread, because the camera can close
                    // before the writer runs and the fix it was following goes with it.
                    still = new DrawnStill(getContext(), image, mirrored, effect, file, quality,
                            exifParameters, getLocation(),
                            written -> mMainHandler.post(() -> {
                                if (!completePendingImage(operationId)) return;
                                if (written) showImageConfirmation(file);
                                else onImageFailed(CameraErrors.writeFailed(
                                        "Could not write the drawn picture", file, null));
                            }));
                } catch (RuntimeException | OutOfMemoryError error) {
                    Log.e(TAG, "Failed to copy the still to draw", error);
                    if (completePendingImage(operationId)) {
                        onImageFailed(CameraErrors.fromThrowable(
                                "Could not copy the still to draw", error));
                    }
                    return;
                }
                AsyncTask.THREAD_POOL_EXECUTOR.execute(still);
            }

            @Override public void onError(@NonNull ImageCaptureException error) {
                if (!completePendingImage(operationId)) return;
                Log.w(TAG, "Image capture failed", error);
                onImageFailed(fromImageCapture(error, file));
            }
        });
    }

    /** Writes the JPEG half of a RAW_JPEG capture. */
    @MainThread
    private void saveJpeg(@NonNull RawCapture capture, @NonNull ImageProxy image, int quality) {
        File file = capture.jpeg;
        if (file == null || capture.jpegDelivered) {
            image.close();
            return;
        }
        capture.jpegDelivered = true;
        // Read now rather than on the writer's thread, because the camera can close before the
        // writer runs and the fix it was following goes with it.
        Location location = getLocation();
        JpegSaver saver;
        try {
            saver = new JpegSaver(getContext(), image, quality, capture.mirrored, file,
                    capture.exifParameters) {
                @Nullable
                @Override
                protected Location getLocation() {
                    return location;
                }

                @Override
                protected void onPostExecute(Boolean saved) {
                    capture.picture.onWritten(file, Boolean.TRUE.equals(saved));
                }
            };
        } catch (RuntimeException | OutOfMemoryError error) {
            Log.e(TAG, "Failed to copy the JPEG", error);
            capture.picture.onWritten(file,
                    CameraErrors.fromThrowable("Could not copy the JPEG", error));
            onRawImageDelivered(capture);
            return;
        }
        saver.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
        onRawImageDelivered(capture);
    }

    /** Hands a paired frame to the writer, or closes it if no capture is waiting for it. */
    @MainThread
    private void writeDng(@NonNull RawCapturePairer.Pairing<TotalCaptureResult> pairing) {
        RawCapture capture = mRawCapture;
        if (capture == null || capture.dngDelivered) {
            pairing.frame.close();
            return;
        }
        capture.dngDelivered = true;
        // Read now rather than on the writer's thread, because the camera can close before the
        // writer runs and the fix it was following goes with it.
        Location location = getLocation();
        new DngWriter(capture.characteristics, pairing,
                DngWriter.exifOrientation(capture.rotation, capture.mirrored), capture.dng) {
            @Nullable
            @Override
            protected Location getLocation() {
                return location;
            }

            @Override
            protected void onPostExecute(Boolean saved) {
                capture.picture.onWritten(capture.dng, Boolean.TRUE.equals(saved));
            }
        }.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
        onRawImageDelivered(capture);
    }

    /** Ends the camera's part of a capture once every image it owes has reached a writer. */
    @MainThread
    private void onRawImageDelivered(@NonNull RawCapture capture) {
        if (mRawCapture != capture || !capture.dngDelivered
                || (capture.jpeg != null && !capture.jpegDelivered)) {
            return;
        }
        mRawCapture = null;
        completePendingImage(capture.operationId);
    }

    /**
     * Gives up on whatever the capture in flight has not yet handed to a writer. Its picture
     * reports the failure once anything already being written has finished.
     *
     * @param error why, which the picture reports
     * @return whether there was a capture to give up on
     */
    @MainThread
    private boolean abandonRawCapture(@NonNull CameraError error) {
        RawCapture capture = mRawCapture;
        mRawCapture = null;
        mRawPairer.clear();
        if (capture == null) return false;
        if (capture.jpeg != null && !capture.jpegDelivered) {
            capture.picture.onWritten(capture.jpeg, error);
        }
        if (!capture.dngDelivered) {
            capture.picture.onWritten(capture.dng, error);
        }
        return true;
    }

    /** A RAW or RAW_JPEG capture whose images have not all reached a writer yet. */
    private static final class RawCapture {
        /** The operation the capture belongs to, ended once every image is delivered. */
        final long operationId;
        /** Where the JPEG goes, or null for a capture that writes only the DNG. */
        @Nullable final File jpeg;
        /** Where the DNG goes. */
        @NonNull final File dng;
        /** The shutter press, told as each file is written or lost. */
        @NonNull final PendingPicture picture;
        /** The bound camera's, which DngCreator reads the sensor's description from. */
        @NonNull final CameraCharacteristics characteristics;
        /** Whether the picture is mirrored, as a front lens's preview is. */
        final boolean mirrored;
        /** How the picture was taken, described as it was asked for, for the JPEG's Exif. */
        @NonNull final ExifCaptureParameters exifParameters;
        /** How far the frame is turned, which only arrives with the frame. */
        int rotation;
        /** Whether the JPEG has been handed to its writer. */
        boolean jpegDelivered;
        /** Whether the DNG has been handed to its writer, or given up on. */
        boolean dngDelivered;

        RawCapture(long operationId, @Nullable File jpeg, @NonNull File dng,
                @NonNull PendingPicture picture, @NonNull CameraCharacteristics characteristics,
                boolean mirrored, @NonNull ExifCaptureParameters exifParameters) {
            this.operationId = operationId;
            this.jpeg = jpeg;
            this.dng = dng;
            this.picture = picture;
            this.characteristics = characteristics;
            this.mirrored = mirrored;
            this.exifParameters = exifParameters;
        }
    }

    /**
     * Writes the Exif CameraX leaves out (timezone offsets, sub-second times, pixel dimensions,
     * what the fix knows beyond its coordinate, how the picture was taken, and a thumbnail), as
     * the other two backends do, then runs {@code then} on the main thread. The caller is told
     * only after, so it never reads a file being rewritten.
     */
    private void finishExif(@NonNull File file, @Nullable Location location,
            @NonNull ExifCaptureParameters exifParameters, @NonNull Runnable then) {
        finishExif(file, location, exifParameters, AsyncTask.THREAD_POOL_EXECUTOR, then);
    }

    /** {@link #finishExif}, writing on {@code executor}. */
    private void finishExif(@NonNull File file, @Nullable Location location,
            @NonNull ExifCaptureParameters exifParameters, @NonNull Executor executor,
            @NonNull Runnable then) {
        executor.execute(() -> {
            writeExif(getContext(), file, location, exifParameters);
            mMainHandler.post(then);
        });
    }

    /** The Exif {@link #finishExif} writes, which never fails the capture. */
    @VisibleForTesting
    @WorkerThread
    static void writeExif(@NonNull Context context, @NonNull File file,
            @Nullable Location location, @NonNull ExifCaptureParameters exifParameters) {
        try {
            Exif exif = new Exif(file);
            exif.attachTimestamp();
            exif.attachCaptureDevice(context);
            exif.attachThumbnail();
            exifParameters.applyTo(exif);
            if (location != null) {
                exif.attachLocation(location);
            } else {
                // We never ask the camera for a fix, so a location its own Exif carries is one of
                // its defaults, such as the emulator's 0, 0, and not where the picture was taken.
                exif.removeLocation();
            }
            exif.save();
        } catch (ExifNoRoomException error) {
            // The picture keeps everything else, and is never failed over its metadata.
            Log.w(TAG, "Saved the picture without some of its Exif tags", error);
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Unable to finish the Exif on a CameraX capture", error);
        }
    }

    /**
     * The Exif a picture taken now should carry about how it was taken: the camera's optics,
     * read through the camera2 characteristics underneath, and the zoom, exposure compensation,
     * flash and photo mode CameraX was asked for.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @NonNull
    private ExifCaptureParameters exifCaptureParameters() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return new ExifCaptureParameters();
        }
        CameraInfo info = camera.getCameraInfo();
        ExifCaptureParameters parameters;
        try {
            parameters = ExifCaptureParameters.forCamera(
                    (CameraManager) getContext().getSystemService(Context.CAMERA_SERVICE),
                    CameraInfoAnswers.camera2(info).getCameraId());
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Unable to describe the camera for a picture's Exif", error);
            parameters = new ExifCaptureParameters();
        }
        ZoomState zoom = CameraInfoAnswers.zoomState(info).getValue();
        if (zoom != null) {
            parameters.setZoomRatio(zoom.getZoomRatio());
        }
        return parameters
                .setExposureCompensation(info.getExposureState().getExposureCompensationIndex())
                .setFlash(getEffectiveFlash(), info.hasFlashUnit())
                .setPhotoMode(getPhotoModeInUse());
    }

    private void scheduleImageTimeout(long operationId, long delayMillis) {
        cancelImageTimeout();
        mImageTimeoutTask = () -> {
            if (operationId != mImageOperationId || mPendingImageFile == null) return;
            failPendingImage(new CameraError.Unknown("CameraX image capture timed out"));
        };
        mMainHandler.postDelayed(mImageTimeoutTask, delayMillis);
    }

    private boolean completePendingImage(long operationId) {
        if (operationId != mImageOperationId || mPendingImageFile == null) return false;
        mImageOperationId++;
        mPendingImageFile = null;
        mPendingImageExposed = false;
        cancelImageTimeout();
        // Posted, because a rebind from inside this CameraX callback would tear down the
        // pipeline that is still reporting.
        mMainHandler.post(this::rebindForSettledSize);
        mMainHandler.post(this::onPictureSettled);
        return true;
    }

    private void failPendingImage(@NonNull CameraError error) {
        if (mPendingImageFile == null) return;
        Log.e(TAG, error.getMessage());
        mImageOperationId++;
        mPendingImageFile = null;
        mPendingImageExposed = false;
        cancelImageTimeout();
        // A RAW capture reports through its picture, once whatever it already handed to a writer
        // has finished.
        if (!abandonRawCapture(error)) onImageFailed(error);
        mMainHandler.post(this::rebindForSettledSize);
        mMainHandler.post(this::onPictureSettled);
    }

    /**
     * Carries out what waited for a picture past its shutter: a close lets the camera go, unless
     * it has been opened again since, and a lens switch takes effect.
     */
    @MainThread
    private void onPictureSettled() {
        if (mPendingImageFile != null) return;
        if (mLongExposureApplied) {
            // The preview's exposure, held to a frame, comes back.
            mLongExposureApplied = false;
            applyRequestOptionsOnMainThread();
        }
        if (mClosingAfterPicture) {
            mClosingAfterPicture = false;
            if (!mOpenRequested && !mDestroyed && !isRecordingUnderWay()) {
                applyPendingLensFacing();
                releaseAllUseCases();
                moveLifecycleTo(Lifecycle.State.CREATED);
                mState = State.CLOSED;
                publishSnapshot();
                return;
            }
        }
        if (mPendingLensFacing != null && !isRecordingUnderWay()) {
            applyPendingLensFacing();
            publishSnapshot();
            if (mOpenRequested && !mPaused) reconcileUseCases(true);
        }
        // A host that stopped or came back while the picture finished.
        updateBackendLifecycle();
    }

    private void cancelImageTimeout() {
        if (mImageTimeoutTask == null) return;
        mMainHandler.removeCallbacks(mImageTimeoutTask);
        mImageTimeoutTask = null;
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @Override public void startRecording(File file) {
        if (file == null) throw new NullPointerException("file cannot be null");
        runOnMainThread(() -> startRecordingOnMainThread(file));
    }

    @SuppressLint("MissingPermission")
    private void startRecordingOnMainThread(@NonNull File file) {
        if (!mOpenRequested || mPaused || mState != State.OPEN || isRecordingUnderWay()) {
            Log.w(TAG, "Cannot start recording in the current CameraX state: " + mState);
            onVideoFailed(isRecordingUnderWay()
                    ? new CameraError.Cancelled("A recording is running")
                    : notOpenError("The camera is not open to record"));
            return;
        }
        if (isHeldByRecordingBeside()) {
            // A recording needs a bind of its own, and binding again unbinds both cameras bound
            // together, which would end the recording beside this one.
            String reason = "Cannot start recording while the camera beside this one records";
            Log.w(TAG, reason);
            onVideoFailed(new CameraError.Cancelled(reason));
            return;
        }
        int slowMotionFrameRate = getSlowMotionFrameRate();
        int timeLapseSpeed = getTimeLapseSpeed();
        if (slowMotionFrameRate > 0 && timeLapseSpeed > 1) {
            // A recording cannot play both faster and slower than it happened, and recording it at
            // either speed alone is a speed nobody asked for.
            String reason = "A recording cannot be both a time-lapse and slow motion";
            Log.w(TAG, reason);
            onVideoFailed(new CameraError.UnsupportedFeature(reason));
            return;
        }
        CameraXSlowMotion.Choice slowMotion = null;
        if (slowMotionFrameRate > 0) {
            // Refused rather than recorded at the normal rate, as on Camera2. A slow-motion
            // session carries no effect, so frames being drawn refuse it too.
            boolean drawing = getFrameRenderer() != null || getCameraTextureProvider() != null;
            // Nor does a camera bound beside another view's, which shares one bind with it.
            slowMotion = drawing || mBesideOthers ? null : slowMotionFor(slowMotionFrameRate);
            if (slowMotion == null) {
                String reason = "This camera cannot record slow motion at " + slowMotionFrameRate
                        + " frames a second" + (drawing ? " while frames are drawn"
                        : mBesideOthers ? " beside another camera" : "");
                Log.w(TAG, reason);
                onVideoFailed(new CameraError.UnsupportedFeature(reason));
                return;
            }
        }
        if (slowMotion == null && timeLapseSpeed <= 1 && recordsSound()
                && !PermissionChecker.hasPermissions(
                        getContext(), Manifest.permission.RECORD_AUDIO)) {
            // Refused, as Camera2's and the old API's recorders refuse it, rather than recorded
            // without the sound it was asked for. A time-lapse or slow motion records no sound,
            // and so goes ahead without the permission.
            Log.w(TAG, "A recording with sound needs the RECORD_AUDIO permission");
            onVideoFailed(new CameraError.PermissionDenied(Manifest.permission.RECORD_AUDIO));
            return;
        }
        if (timeLapseSpeed > 1) {
            startOwnRecording(file, timeLapseSpeed);
            return;
        }
        if (slowMotion == null && (recordsOwnFor(getQuality(), getAspectRatio())
                || sharesStreamFor(getQuality(), getAspectRatio()))) {
            startOwnRecording(file, 1);
            return;
        }
        // Before the recorder is built, which leaves out sound recorded apart.
        boolean ownSound = slowMotion == null && prepareRecordingSound(file);
        long operationId = ++mVideoOperationId;
        mRecordedVideoDurationMillis = 0;
        mRecordingPaused = false;
        CameraInfo cameraInfo = mActiveCamera == null ? null : mActiveCamera.getCameraInfo();
        Recorder recorder;
        if (slowMotion != null) {
            // Bare but for its rotation and the frame times: the session refuses a recording that
            // names a mirror mode or a frame rate of its own, and has no room for stabilization
            // or HDR.
            recorder = newRecorderBuilder()
                    .setQualitySelector(QualitySelector.from(slowMotion.mQuality)).build();
            VideoCapture.Builder<Recorder> videoBuilder = new VideoCapture.Builder<>(recorder)
                    .setTargetRotation(getTargetRotation());
            applyFrameTimes(videoBuilder);
            mVideoCapture = videoBuilder.build();
            mSlowMotion = slowMotion;
        } else {
            recorder = createRecorder(recorderAspectRatio(), cameraInfo);
            mVideoCapture = createVideoCapture(recorder, cameraInfo);
            mRecordingQuality = getQuality();
            mRecordingAspectRatio = getAspectRatio();
        }
        // The recording shares the preview's crop, which a 16:9 recording beside a 4:3 preview
        // narrows, so the preview is carried to the new crop rather than snapped to it.
        expectPreviewTransition();
        boolean bound = reconcileUseCases(false);
        if (!bound && slowMotion == null && recorderAspectRatio() != AspectRatio.RATIO_DEFAULT) {
            // Where CameraX shares one stream between the preview and the recording, as it did
            // on the API 28 emulator, it has no size for a shape apart from the preview's. The
            // recording goes ahead in CameraX's own shape rather than not at all.
            Log.w(TAG, "CameraX cannot record in " + getAspectRatio() + " beside this preview;"
                    + " recording in its own shape");
            recorder = createRecorder(AspectRatio.RATIO_DEFAULT, cameraInfo);
            mVideoCapture = createVideoCapture(recorder, cameraInfo);
            mRecordingAspectRatio = CameraView.AspectRatio.AUTO;
            bound = reconcileUseCases(false);
        }
        if (!bound) {
            mVideoCapture = null;
            mSlowMotion = null;
            reconcileUseCases(false);
            Log.w(TAG, slowMotion != null
                    ? "CameraX could not bind a slow-motion session"
                    : "CameraX could not bind Preview and VideoCapture together");
            onVideoFailed(new CameraError.UnsupportedFeature(slowMotion != null
                    ? "This camera cannot record slow motion with its current settings"
                    : "This camera cannot record with its current settings"));
            return;
        }
        try {
            PendingRecording pending = recorder.prepareRecording(getContext(), outputOptions(
                    file, getMaxVideoSize(), getMaxVideoDuration(), getLocation()));
            // A slow-motion recording has no sound, since sound slowed that far is noise. Nor
            // one whose sound is recorded apart, to be written into the finished movie.
            if (slowMotion == null && !ownSound && recordsSound()
                    && PermissionChecker.hasPermissions(
                            getContext(), Manifest.permission.RECORD_AUDIO)) {
                pending = pending.withAudioEnabled();
            }
            // For the Recorder just built, which may be in CameraX's own shape rather than the
            // one asked for. A recording that can't move to the other camera may still be carried
            // through a bind of this one, which binds an effect to copy frames from for a stream
            // attached during it.
            mPersistent = slowMotion == null && (isLensSwitchWhileRecordingSupported(
                    mRecordingQuality, mRecordingAspectRatio) || carriesThroughABind());
            if (mPersistent) pending = persistent(pending);
            mVideoFile = file;
            mVideoStarted = false;
            endStreamsAttachedDuringRecording();
            mState = State.RECORDING;
            onRecordingStarting();
            // The Recorder starts on its own executor and says so later on this thread, by which
            // time it can have taken frames, so the camera's motion hears of frames from now.
            onRecorderStarting();
            mVideoRecording = pending.start(mMainExecutor, event -> handleVideoEvent(operationId, file, event));
            scheduleRecordingStartTimeout(operationId);
            publishSnapshot();
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to start CameraX recording", error);
            mVideoCapture = null;
            mSlowMotion = null;
            mVideoFile = null;
            mVideoRecording = null;
            endStreamsAttachedDuringRecording();
            cancelRecordingTimeouts();
            mState = State.OPEN;
            reconcileUseCases(false);
            publishSnapshot();
            onVideoFailed(CameraErrors.writeFailed("Unable to start CameraX recording", file,
                    error));
        }
    }

    private void handleVideoEvent(long operationId, @NonNull File file, @NonNull VideoRecordEvent event) {
        if (operationId != mVideoOperationId) return;
        mRecordedVideoDurationMillis = Math.max(mRecordedVideoDurationMillis,
                event.getRecordingStats().getRecordedDurationNanos() / 1_000_000L);
        if (event instanceof VideoRecordEvent.Start) {
            // The encoder takes the frames captured from when it started, which it says here,
            // a moment or more later.
            onRecorderStarted();
            mVideoStarted = true;
            noteStreamSharing();
            cancelRecordingStartTimeout();
            mState = State.RECORDING;
            publishSnapshot();
            copyStreamsUnderRecording();
            return;
        }
        if (event instanceof VideoRecordEvent.Status) {
            // The duration cap counts recorded time, which stands still while paused.
            if (!mRecordingPaused) {
                scheduleDurationStop(operationId);
            }
            return;
        }
        if (!(event instanceof VideoRecordEvent.Finalize)) return;
        VideoRecordEvent.Finalize finalized = (VideoRecordEvent.Finalize) event;
        CameraError error = fromFinalize(finalized.getError(), finalized.getCause(), file);
        if (error != null) {
            Log.e(TAG, "CameraX recording failed: " + describeFinalize(finalized),
                    finalized.getCause());
        }
        onRecordingFinalized(file, error);
    }

    /**
     * The error for a recording CameraX finalized, or null for one that finished, including one
     * that stopped at its duration or size limit. A finished recording with no file failed too.
     */
    @VisibleForTesting
    @Nullable
    static CameraError fromFinalize(int error, @Nullable Throwable cause, @NonNull File file) {
        switch (error) {
            case VideoRecordEvent.Finalize.ERROR_NONE:
            case VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED:
            case VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED:
                return file.exists() ? null
                        : new CameraError.Unknown("The recording left no file", cause);
            case VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE:
                return new CameraError.StorageFull("No room left for the recording", cause);
            case VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE:
                // A close stops the recording first, so a source gone under it is a camera lost.
                return new CameraError.CameraDisconnected(
                        "The camera stopped feeding the recording", cause);
            case VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED:
                return new CameraError.Cancelled("The recording was abandoned", cause);
            default:
                return CameraErrors.writeFailed(
                        "The recording failed with error " + error, file, cause);
        }
    }

    /**
     * Settles the camera once a recording has ended, and tells the caller how it went. It can
     * arrive after the camera closed, and after the host is gone, since a close stops the
     * recording rather than waiting for it.
     */
    @MainThread
    @VisibleForTesting
    void onRecordingFinalized(@NonNull File file, @Nullable CameraError error) {
        if (mVideoStarted) {
            mVideoStarted = false;
            onRecordingStopped();
        }
        cancelDurationStop();
        cancelRecordingTimeouts();
        mVideoOperationId++;
        mVideoRecording = null;
        mVideoCapture = null;
        mTimeLapse = null;
        mOwnRecordingSize = null;
        mOwnRecordingFrameRate = 0;
        mSlowMotion = null;
        mVideoFile = null;
        endStreamsAttachedDuringRecording();
        boolean sameLens = keepsLensAfterRecording();
        applyPendingLensFacing();
        if (mCriticalCameraFailure) {
            releaseAllUseCases();
            moveLifecycleTo(Lifecycle.State.CREATED);
            mState = State.ERROR;
        } else if (mOpenRequested && isHostActive()) {
            mState = State.OPEN;
            if (!mPaused) rebindAfterRecording(sameLens);
        } else {
            releaseAllUseCases();
            moveLifecycleTo(Lifecycle.State.CREATED);
            mState = mOpenRequested ? State.SUSPENDED : State.CLOSED;
        }
        publishSnapshot();
        if (error == null) {
            showVideoConfirmation(file);
        } else {
            onVideoFailed(error);
        }
    }

    @NonNull private static String describeFinalize(@NonNull VideoRecordEvent.Finalize event) {
        return String.format(Locale.US, "error=%d, stats=%s", event.getError(), event.getRecordingStats());
    }

    /** The recording, kept going when its VideoCapture is bound to another camera. */
    @OptIn(markerClass = ExperimentalPersistentRecording.class)
    @NonNull
    private static PendingRecording persistent(@NonNull PendingRecording pending) {
        return pending.asPersistentRecording();
    }

    /**
     * Starts a time-lapse, recorded into an encoder of ours that the render thread of the effect
     * on the preview draws the frames it keeps into: see {@link #mOwnRecording}.
     *
     * <p>The file is the one CameraX's Recorder wrote for a time-lapse: the size the quality
     * records at, upright and cut to the view's shape where a view port cuts the preview, at the
     * codec asked for or else the profile's, at the time-lapse's frame rate. The size it stops
     * at is the recorder's to keep, and the duration the time-lapse's: it keeps no frame that
     * would play past it, and the recording stops once it has run that long at its speed.</p>
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @MainThread
    private void startOwnRecording(@NonNull File file, int speed) {
        Camera camera = mActiveCamera;
        CameraInfo info = camera == null ? null : camera.getCameraInfo();
        int aspectRatio = recorderAspectRatio();
        Quality quality = info == null ? null : videoQualityOn(info, getQuality(), aspectRatio);
        Size videoSize = quality == null ? null : videoSizeOf(info, quality, aspectRatio);
        CamcorderProfile profile = quality == null ? null : profileFor(info, quality);
        if (videoSize == null || profile == null || mGlUnavailable) {
            Log.w(TAG, mGlUnavailable ? "CameraX cannot draw a recording of ours without GL"
                    : "CameraX has no profile to record this recording of ours with");
            onVideoFailed(new CameraError.UnsupportedFeature(
                    "This camera cannot record with its current settings"));
            return;
        }
        boolean viewPort = hasViewPort();
        Size size = ownRecordingSize(videoSize, getRelativeCameraOrientation(),
                viewPort ? getWidth() : 0, viewPort ? getHeight() : 0);
        CameraView.VideoCodec codec = videoCodec();
        long maxDuration = getMaxVideoDuration();
        long maxSize = getMaxVideoSize();
        TimeLapse timeLapse = speed > 1 ? new TimeLapse(speed, TIME_LAPSE_FRAME_RATE,
                Math.max(0, maxDuration)) : null;
        int encoder = codec == CameraView.VideoCodec.AUTO ? profile.videoCodec
                : VideoFormats.mediaRecorderEncoder(codec);
        long fileLimit = maxSize == CameraView.INDEFINITE_VIDEO_SIZE ? 0 : maxSize;
        // Before the recorder is built, which then leaves out sound recorded apart.
        boolean ownSound = timeLapse == null && prepareRecordingSound(file);
        OwnRecording recording;
        try {
            if (timeLapse != null) {
                recording = OwnRecording.prepare(file, profile, size, encoder,
                        timeLapseBitRate(profile, size, codec, getVideoBitRate()), fileLimit,
                        getLocation(), timeLapse, speed, mOwnRecordingListener);
            } else if (Build.VERSION.SDK_INT >= 24) {
                recording = OwnRecording.prepareRealTime(file, profile, size, encoder,
                        realTimeBitRate(profile, size, codec, getVideoBitRate()), fileLimit,
                        getLocation(), recordsSound() && !ownSound
                                ? recorderSound(info, quality, profile) : null,
                        mOwnRecordingListener);
            } else {
                throw new IOException("A recording of ours at its own pace needs API 24");
            }
        } catch (IOException error) {
            Log.e(TAG, "Unable to set up the recording's recorder", error);
            onVideoFailed(CameraErrors.writeFailed("Unable to start CameraX recording", file,
                    error));
            return;
        }
        long operationId = ++mVideoOperationId;
        mRecordedVideoDurationMillis = 0;
        mRecordingPaused = false;
        mTimeLapse = timeLapse;
        // The preview streams at the recording's size and rate, which its frames are drawn into.
        mOwnRecordingSize = timeLapse == null ? videoSize : null;
        int asked = steadyFrameRate();
        mOwnRecordingFrameRate = timeLapse != null ? 0
                : asked > 0 ? asked : profile.videoFrameRate;
        mRecordingQuality = getQuality();
        mRecordingAspectRatio = getAspectRatio();
        // Binds an effect on the preview, whose render thread draws the time-lapse.
        boolean bound = reconcileUseCases(false);
        mOwnRecording = recording;
        mOwnRecordingDisplayRotation = getDisplayRotation();
        if (!bound || !drawOwnRecording()) {
            mOwnRecording = null;
            mTimeLapse = null;
            mOwnRecordingSize = null;
            mOwnRecordingFrameRate = 0;
            recording.stop();
            reconcileUseCases(false);
            Log.w(TAG, "CameraX could not bind an effect to draw the time-lapse");
            onVideoFailed(new CameraError.UnsupportedFeature(
                    "This camera cannot record with its current settings"));
            return;
        }
        // Drawn by our effect, which the bind on the other camera keeps.
        mPersistent = true;
        mVideoFile = file;
        mVideoStarted = false;
        endStreamsAttachedDuringRecording();
        mState = State.RECORDING;
        onRecordingStarting();
        onRecorderStarting();
        if (timeLapse == null) {
            // Its recorder starts once the camera's frames reach it, through the bind just
            // asked for: started now, it would record sound alone until they did. See
            // mOwnRecordingListener.
            scheduleRecordingStartTimeout(operationId);
            publishSnapshot();
            recording.startOnFirstFrame();
            return;
        }
        try {
            recording.start();
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to start the time-lapse's recorder", error);
            mOwnRecording = null;
            mTimeLapse = null;
            mOwnRecordingSize = null;
            mOwnRecordingFrameRate = 0;
            mVideoFile = null;
            recording.stop();
            mState = State.OPEN;
            reconcileUseCases(false);
            publishSnapshot();
            onVideoFailed(CameraErrors.writeFailed("Unable to start CameraX recording", file,
                    error));
            return;
        }
        // MediaRecorder has started by the time start() returns, unlike the Recorder.
        onOwnRecorderStarted();
    }

    /** Carries on once {@link #mOwnRecording}'s recorder has started. */
    @MainThread
    private void onOwnRecorderStarted() {
        cancelRecordingStartTimeout();
        onRecorderStarted();
        mVideoStarted = true;
        scheduleDurationStop(mVideoOperationId);
        publishSnapshot();
        copyStreamsUnderRecording();
    }

    /**
     * Whether the recording being set up or made is drawn into an encoder of ours from the
     * preview's stream: a time-lapse, or one at the camera's own pace. Each is drawn by an effect
     * on the preview, and binds no VideoCapture.
     */
    @MainThread
    private boolean drawsOwnRecording() {
        return mTimeLapse != null || mOwnRecordingSize != null;
    }

    /**
     * Has the render thread of the effect bound on the preview draw {@link #mOwnRecording} from
     * the camera bound now, as Camera2's renderer draws a recording carried on to another
     * camera: turned upright for the display as it was when the recording started, mirrored as
     * this camera's preview is, and the middle of the frame kept in the file's shape.
     *
     * @return whether an effect is bound to draw it
     */
    @MainThread
    private boolean drawOwnRecording() {
        OwnRecording recording = mOwnRecording;
        FrameEffect source = mFramesSource;
        if (recording == null || source == null) return false;
        int cameraRotation = getRelativeImageOrientation(mOwnRecordingDisplayRotation,
                getSensorOrientation(), mFrontFacing, false);
        boolean mirrored = mFrontFacing;
        Size recorded = recording.getSize();
        recording.drawFrom(source.getRenderThread(), (surfaceTextureMatrix, into) -> {
            // The file is upright, so it is tagged with no turn.
            float[] matrix = GlMath.carriedRecordingMatrix(surfaceTextureMatrix, 0,
                    cameraRotation, mirrored);
            Size buffer = source.getInputSize();
            if (buffer != null) {
                matrix = GlMath.multiply(matrix,
                        GlMath.carriedCrop(recorded, buffer, null, 0, cameraRotation));
            }
            System.arraycopy(matrix, 0, into, 0, into.length);
        }, cameraRotation, mirrored);
        return true;
    }

    /** Hears how {@link #mOwnRecording} goes, ignoring any recording since let go. */
    private final OwnRecording.Listener mOwnRecordingListener =
            new OwnRecording.Listener() {
                @Override
                public void onLimitReached(@NonNull OwnRecording recording) {
                    if (recording != mOwnRecording) return;
                    onRecorderStoppedItself();
                    stopRecordingOnMainThread();
                }

                @Override
                public void onStarted(@NonNull OwnRecording recording) {
                    if (recording != mOwnRecording) return;
                    onOwnRecorderStarted();
                }

                @Override
                public void onStopped(@NonNull OwnRecording recording,
                        @Nullable Exception error) {
                    if (recording != mOwnRecording) return;
                    mOwnRecording = null;
                    File file = recording.getFile();
                    onRecordingFinalized(file, error == null ? null
                            : CameraErrors.writeFailed("Unable to finish the recording", file,
                                    error));
                }
            };

    /**
     * The size a recording of ours is written at: the size the quality records at, turned
     * upright for the display, and cut about its middle to the view's shape where a view port
     * cuts the preview, as CameraX's Recorder wrote one drawn through an effect.
     *
     * @param relativeRotation how far the camera's buffer is turned clockwise to be shown
     * @param viewWidth the view's width, or 0 where no view port cuts the preview
     * @param viewHeight the view's height, or 0 where no view port cuts the preview
     */
    @VisibleForTesting
    @NonNull
    static Size ownRecordingSize(@NonNull Size videoSize, int relativeRotation, int viewWidth,
            int viewHeight) {
        boolean quarterTurned = relativeRotation % 180 != 0;
        long width = quarterTurned ? videoSize.getHeight() : videoSize.getWidth();
        long height = quarterTurned ? videoSize.getWidth() : videoSize.getHeight();
        if (viewWidth > 0 && viewHeight > 0) {
            if (width * viewHeight > height * viewWidth) {
                width = height * viewWidth / viewHeight;
            } else {
                height = width * viewHeight / viewWidth;
            }
        }
        // Even sides, which every encoder takes.
        return new Size((int) width & ~1, (int) height & ~1);
    }

    /**
     * The bit rate a time-lapse of ours is encoded at: the one asked for, held to what the encoder
     * takes, or else the profile's, scaled to the size and frame rate recorded as CameraX's
     * Recorder scales it.
     *
     * @param asked the bit rate asked for, or 0 for the profile's
     */
    @VisibleForTesting
    static int timeLapseBitRate(@NonNull CamcorderProfile profile, @NonNull Size size,
            @NonNull CameraView.VideoCodec codec, int asked) {
        if (asked > 0) return VideoFormats.clampBitRate(codec, asked);
        double scale = (double) size.getWidth() * size.getHeight()
                / ((double) profile.videoFrameWidth * profile.videoFrameHeight)
                * TIME_LAPSE_FRAME_RATE / Math.max(1, profile.videoFrameRate);
        return (int) Math.max(1, Math.round(profile.videoBitRate * scale));
    }

    /**
     * The sound CameraX's Recorder would record for this quality, which a recording of ours
     * records too, so that it sounds as the Recorder's would. The Recorder is asked for AAC where
     * the device encodes it (see {@link #newRecorderBuilder}), and takes its channels, rate and
     * bit rate from the camera's first AAC-LC profile for the quality; without one, it records
     * mono at 44.1 kHz, its bit rate scaled from 156 kb/s for stereo at 48 kHz (CameraX 1.7.0's
     * AudioConfigUtil and its resolvers). Before API 31, which lists no profiles, the camcorder
     * profile's settings are taken.
     */
    @OptIn(markerClass = {ExperimentalCamera2Interop.class, ExperimentalMimeTypeApi.class})
    @NonNull
    private static OwnRecording.Sound recorderSound(@NonNull CameraInfo info,
            @NonNull Quality quality, @NonNull CamcorderProfile profile) {
        if (Build.VERSION.SDK_INT < 31) {
            return new OwnRecording.Sound(profile.audioChannels, profile.audioSampleRate,
                    profile.audioBitRate);
        }
        List<EncoderProfiles.AudioProfile> listed = Collections.emptyList();
        try {
            EncoderProfiles profiles = CamcorderProfile.getAll(
                    CameraInfoAnswers.camera2(info).getCameraId(), camcorderQuality(quality));
            if (profiles != null) listed = profiles.getAudioProfiles();
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Unable to read the camera's sound profiles", unavailable);
        }
        boolean aac;
        try {
            aac = Recorder.getSupportedAudioMimeTypes().contains(MediaFormat.MIMETYPE_AUDIO_AAC);
        } catch (RuntimeException unavailable) {
            aac = false;
        }
        return recorderSound(listed, aac);
    }

    /**
     * {@link #recorderSound(CameraInfo, Quality, CamcorderProfile)} from the camera's sound
     * profiles for the quality, and whether the Recorder asks for AAC.
     */
    @RequiresApi(31)
    @VisibleForTesting
    @NonNull
    static OwnRecording.Sound recorderSound(@NonNull List<EncoderProfiles.AudioProfile> listed,
            boolean aacAsked) {
        for (EncoderProfiles.AudioProfile audio : listed) {
            if (!aacAsked || (MediaFormat.MIMETYPE_AUDIO_AAC.equals(audio.getMediaType())
                    && audio.getProfile() == MediaCodecInfo.CodecProfileLevel.AACObjectLC)) {
                return new OwnRecording.Sound(audio.getChannels(), audio.getSampleRate(),
                        audio.getBitrate());
            }
        }
        int channels = 1;
        int sampleRate = 44_100;
        return new OwnRecording.Sound(channels, sampleRate,
                (int) (156_000.0 * channels / 2 * sampleRate / 48_000));
    }

    /**
     * The bit rate a recording of ours at the camera's own pace is encoded at: the one asked
     * for, held to what the encoder takes, or else the profile's, scaled to the size recorded,
     * as Camera2's recorder takes the profile's.
     *
     * @param asked the bit rate asked for, or 0 for the profile's
     */
    @VisibleForTesting
    static int realTimeBitRate(@NonNull CamcorderProfile profile, @NonNull Size size,
            @NonNull CameraView.VideoCodec codec, int asked) {
        if (asked > 0) return VideoFormats.clampBitRate(codec, asked);
        double scale = (double) size.getWidth() * size.getHeight()
                / ((double) profile.videoFrameWidth * profile.videoFrameHeight);
        return (int) Math.max(1, Math.round(profile.videoBitRate * scale));
    }

    /**
     * The camera's profile for a quality, which a time-lapse of ours is set up from, or its
     * highest where it has none for it; null for a camera with no profile.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private static CamcorderProfile profileFor(@NonNull CameraInfo info,
            @NonNull Quality quality) {
        int cameraId;
        try {
            cameraId = Integer.parseInt(CameraInfoAnswers.camera2(info).getCameraId());
        } catch (RuntimeException notNumbered) {
            return null;
        }
        for (int camcorderQuality : new int[] {camcorderQuality(quality),
                CamcorderProfile.QUALITY_HIGH}) {
            if (CamcorderProfile.hasProfile(cameraId, camcorderQuality)) {
                return CamcorderProfile.get(cameraId, camcorderQuality);
            }
        }
        return null;
    }

    /** The profile quality a CameraX quality records at. */
    @VisibleForTesting
    static int camcorderQuality(@NonNull Quality quality) {
        if (Quality.UHD.equals(quality)) return CamcorderProfile.QUALITY_2160P;
        if (Quality.QHD.equals(quality)) {
            return Build.VERSION.SDK_INT >= 30 ? CamcorderProfile.QUALITY_QHD
                    : CamcorderProfile.QUALITY_1080P;
        }
        if (Quality.FHD.equals(quality)) return CamcorderProfile.QUALITY_1080P;
        if (Quality.HD.equals(quality)) return CamcorderProfile.QUALITY_720P;
        if (Quality.SD.equals(quality)) return CamcorderProfile.QUALITY_480P;
        return CamcorderProfile.QUALITY_HIGH;
    }

    @Override public void stopRecording() { runOnMainThread(this::stopRecordingOnMainThread); }

    private void stopRecordingOnMainThread() {
        OwnRecording own = mOwnRecording;
        if (own != null) {
            if (mState == State.STOPPING) return;
            cancelDurationStop();
            mState = State.STOPPING;
            // The recorder keeps the frames drawn until it is told to stop.
            onRecorderStopping();
            own.stop();
            return;
        }
        Recording recording = mVideoRecording;
        if (recording == null || mState == State.STOPPING) return;
        cancelDurationStop();
        mState = State.STOPPING;
        try {
            // The recorder keeps the frames captured until it is told to stop.
            onRecorderStopping();
            recording.stop();
            scheduleRecordingFinalizeTimeout(mVideoOperationId);
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to stop CameraX recording", error);
            File file = mVideoFile;
            mVideoOperationId++;
            mVideoRecording = null;
            mVideoCapture = null;
            mTimeLapse = null;
            mOwnRecordingSize = null;
            mOwnRecordingFrameRate = 0;
            mSlowMotion = null;
            mVideoFile = null;
            endStreamsAttachedDuringRecording();
            cancelRecordingTimeouts();
            boolean sameLens = keepsLensAfterRecording();
            applyPendingLensFacing();
            if (mOpenRequested && isHostActive() && !mCriticalCameraFailure) {
                mState = State.OPEN;
                if (!mPaused) rebindAfterRecording(sameLens);
            } else {
                releaseAllUseCases();
                moveLifecycleTo(Lifecycle.State.CREATED);
                mState = mCriticalCameraFailure ? State.ERROR
                        : (mOpenRequested ? State.SUSPENDED : State.CLOSED);
            }
            publishSnapshot();
            if (file != null) {
                onVideoFailed(CameraErrors.fromThrowable("Unable to stop CameraX recording",
                        error));
            }
        }
    }

    /**
     * CameraX's recorder neither processes its sound for an app nor records from an input or a
     * direction of the app's choosing, so a recording that asks for any of them has its sound
     * recorded apart.
     */
    @Override
    protected boolean recordsSoundItself(boolean processing, boolean input, boolean direction) {
        return !processing && !input && !direction;
    }

    /**
     * Whether a recording is under way, as the main thread sees it: CameraX's, from its start
     * until it finalizes, or a time-lapse of ours, until its recorder has stopped.
     */
    @MainThread
    private boolean isRecordingUnderWay() {
        return mVideoRecording != null || mOwnRecording != null;
    }

    @Override public boolean isRecording() {
        synchronized (mSnapshotLock) {
            return mSnapshotRecording;
        }
    }

    /** CameraX's Recorder pauses on every API level CameraX runs on, and so does a time-lapse. */
    @MainThread
    @Override public boolean isRecordingPauseSupported() {
        return true;
    }

    /**
     * Pauses the Recorder, or a time-lapse's schedule. A time-lapse stamps the frames it keeps on
     * a compressed schedule, and an encoder that took the time it was paused off the frames after
     * it, on the scale they were taken at, would put them behind the frames before it. So the
     * time-lapse's encoder records on, given no frames while the schedule is paused.
     */
    @MainThread
    @Override public void pauseRecording() {
        Recording recording = mVideoRecording;
        OwnRecording own = mOwnRecording;
        if ((recording == null && own == null) || mState == State.STOPPING || mRecordingPaused
                || !isRecordingPauseSupported()) return;
        // The Recorder reads its own clock for the pause a moment later, on its executor.
        long pausedNs = SystemClock.elapsedRealtimeNanos();
        try {
            if (own != null) {
                own.pause();
            } else {
                recording.pause();
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to pause CameraX recording", error);
            return;
        }
        mRecordingPaused = true;
        onRecorderPaused(pausedNs);
        // A stop scheduled for the duration cap would otherwise fire on the wall clock while
        // nothing is being recorded.
        cancelDurationStop();
        publishSnapshot();
    }

    @MainThread
    @Override public void resumeRecording() {
        Recording recording = mVideoRecording;
        OwnRecording own = mOwnRecording;
        if ((recording == null && own == null) || mState == State.STOPPING
                || !mRecordingPaused) return;
        long resumedNs = SystemClock.elapsedRealtimeNanos();
        try {
            if (own != null) {
                own.resume();
            } else {
                recording.resume();
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to resume CameraX recording", error);
            return;
        }
        mRecordingPaused = false;
        // The Recorder leaves all of the pause out of its file.
        onRecorderResumed(resumedNs, 0);
        scheduleDurationStop(mVideoOperationId);
        publishSnapshot();
    }

    @Override public boolean isRecordingPaused() {
        synchronized (mSnapshotLock) {
            return mSnapshotRecordingPaused;
        }
    }

    private void scheduleRecordingStartTimeout(long operationId) {
        cancelRecordingStartTimeout();
        mRecordingStartTimeoutTask = () -> {
            if (operationId != mVideoOperationId || !isRecordingUnderWay()) return;
            Log.e(TAG, "CameraX recording did not start before the timeout");
            stopRecordingOnMainThread();
        };
        mMainHandler.postDelayed(mRecordingStartTimeoutTask, RECORDING_START_TIMEOUT_MILLIS);
    }

    /**
     * Gives up on a stopped recording that does not finalize, in two steps. At the timeout the
     * camera lets go of the recording, which is still finalized as usual if it can be: an encoder
     * that holds back its end of stream, as the API 37 emulator's does, ends once its source is
     * unbound, and the file is then written. A recording that still does not finalize fails.
     */
    @MainThread
    private void scheduleRecordingFinalizeTimeout(long operationId) {
        cancelRecordingFinalizeTimeout();
        mRecordingFinalizeTimeoutTask = () -> {
            if (operationId != mVideoOperationId || mVideoRecording == null) return;
            Log.w(TAG, "CameraX recording did not finalize before the timeout; letting it go");
            // Bound again once the recording finalizes, or once it is abandoned.
            unbindCurrentUseCases();
            mRecordingFinalizeTimeoutTask = () -> abandonRecording(operationId);
            mMainHandler.postDelayed(mRecordingFinalizeTimeoutTask,
                    UNBOUND_RECORDING_FINALIZE_TIMEOUT_MILLIS);
        };
        mMainHandler.postDelayed(mRecordingFinalizeTimeoutTask, RECORDING_FINALIZE_TIMEOUT_MILLIS);
    }

    /** Fails a stopped recording that did not finalize, even once its camera let it go. */
    @MainThread
    private void abandonRecording(long operationId) {
        if (operationId != mVideoOperationId || mVideoRecording == null) return;
        Log.e(TAG, "CameraX recording did not finalize before the timeout");
        Recording recording = mVideoRecording;
        mVideoOperationId++;
        mVideoRecording = null;
        mVideoCapture = null;
        mTimeLapse = null;
        mOwnRecordingSize = null;
        mOwnRecordingFrameRate = 0;
        mSlowMotion = null;
        mVideoFile = null;
        endStreamsAttachedDuringRecording();
        cancelDurationStop();
        cancelRecordingTimeouts();
        try {
            recording.close();
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to close timed-out CameraX recording", error);
        }
        boolean sameLens = keepsLensAfterRecording();
        applyPendingLensFacing();
        if (mOpenRequested && isHostActive() && !mCriticalCameraFailure) {
            mState = State.OPEN;
            if (!mPaused) rebindAfterRecording(sameLens);
        } else {
            releaseAllUseCases();
            moveLifecycleTo(Lifecycle.State.CREATED);
            mState = mCriticalCameraFailure ? State.ERROR
                    : (mOpenRequested ? State.SUSPENDED : State.CLOSED);
        }
        publishSnapshot();
        onVideoFailed(new CameraError.Unknown(
                "The recording did not finalize before the timeout"));
    }

    private void cancelRecordingStartTimeout() {
        if (mRecordingStartTimeoutTask == null) return;
        mMainHandler.removeCallbacks(mRecordingStartTimeoutTask);
        mRecordingStartTimeoutTask = null;
    }

    private void cancelRecordingFinalizeTimeout() {
        if (mRecordingFinalizeTimeoutTask == null) return;
        mMainHandler.removeCallbacks(mRecordingFinalizeTimeoutTask);
        mRecordingFinalizeTimeoutTask = null;
    }

    private void cancelRecordingTimeouts() {
        cancelRecordingStartTimeout();
        cancelRecordingFinalizeTimeout();
    }

    /**
     * Where a recording goes, and the limits it stops at. CameraX holds a recording to these
     * against the media it writes, so the file ends at its limit even when the encoder runs
     * seconds behind the camera, as on a loaded emulator.
     */
    @VisibleForTesting
    @NonNull
    static FileOutputOptions outputOptions(@NonNull File file, long maxSize, long maxDuration,
            @Nullable Location where) {
        FileOutputOptions.Builder output = new FileOutputOptions.Builder(file);
        if (maxSize != CameraView.INDEFINITE_VIDEO_SIZE) output.setFileSizeLimit(maxSize);
        if (maxDuration > 0) output.setDurationLimitMillis(maxDuration);
        if (where != null) output.setLocation(where);
        return output.build();
    }

    /**
     * Stops the recording once it has recorded the maximum duration, which is what holds a
     * limit lowered after the recording started. The limit it started with is CameraX's too (see
     * {@link #outputOptions}): this timer stops at what has been captured when it fires, and
     * an encoder running behind still writes all of it.
     */
    private void scheduleDurationStop(long operationId) {
        cancelDurationStop();
        OwnRecording own = mOwnRecording;
        long remaining = own != null
                ? own.millisUntilLimit(getMaxVideoDuration())
                : remainingDurationMillis(getMaxVideoDuration(), mRecordedVideoDurationMillis);
        if (remaining < 0) return;
        mDurationStopTask = () -> {
            if (operationId == mVideoOperationId && isRecordingUnderWay()) {
                stopRecordingOnMainThread();
            }
        };
        if (remaining == 0) {
            mDurationStopTask.run();
        } else {
            mMainHandler.postDelayed(mDurationStopTask, remaining);
        }
    }

    static long remainingDurationMillis(long maximum, long recorded) {
        if (maximum == CameraView.INDEFINITE_VIDEO_DURATION
                || maximum <= 0 || recorded <= 0) {
            return -1;
        }
        return Math.max(0, maximum - recorded);
    }

    private void cancelDurationStop() {
        if (mDurationStopTask != null) {
            mMainHandler.removeCallbacks(mDurationStopTask);
            mDurationStopTask = null;
        }
    }

    private static boolean supportsHdr(@NonNull CameraInfo cameraInfo) {
        Set<DynamicRange> cameraRanges = cameraInfo.querySupportedDynamicRanges(
                Collections.singleton(DynamicRange.HDR_UNSPECIFIED_10_BIT));
        Set<DynamicRange> videoRanges = CameraInfoAnswers.videoCapabilities(cameraInfo)
                .getSupportedDynamicRanges();
        for (DynamicRange range : videoRanges) {
            if (range.getEncoding() != DynamicRange.ENCODING_SDR && cameraRanges.contains(range)) {
                return true;
            }
        }
        return false;
    }

    @NonNull private DynamicRange selectedDynamicRange(@NonNull CameraInfo cameraInfo) {
        if (getDynamicRange() == CameraView.DynamicRange.SDR) return DynamicRange.SDR;
        Set<DynamicRange> cameraRanges = cameraInfo.querySupportedDynamicRanges(
                Collections.singleton(DynamicRange.HDR_UNSPECIFIED_10_BIT));
        VideoCapabilities capabilities = CameraInfoAnswers.videoCapabilities(cameraInfo);
        for (DynamicRange range : capabilities.getSupportedDynamicRanges()) {
            if (range.getEncoding() != DynamicRange.ENCODING_SDR && cameraRanges.contains(range)) {
                return range;
            }
        }
        Log.w(TAG, "Falling back to SDR because HDR is unavailable for this lens");
        return DynamicRange.SDR;
    }

    /**
     * The size a recording's selector would settle on, as {@link #createRecorder} builds it: the
     * first quality in its order that the camera records in the recording's dynamic range, no
     * higher than FHD beside another camera. In 4:3, CameraX binds a 4:3 size of the camera's own
     * whose height is in that quality's span, stepping down where the camera has none.
     */
    @Override
    @MainThread
    @Nullable
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    public Size getVideoSize(@NonNull CameraView.Quality quality) {
        if (mActiveCamera == null) return null;
        CameraInfo info = mActiveCamera.getCameraInfo();
        if (Build.VERSION.SDK_INT >= 23 && getSlowMotionFrameRate() > 0) {
            CameraXSlowMotion.Choice choice = CameraXSlowMotion.choose(
                    slowMotionRanges(), getSlowMotionFrameRate(), quality);
            return choice == null ? null : QualitySelector.getResolution(info, choice.mQuality);
        }
        return videoSizeOn(info, quality, recorderAspectRatio());
    }

    /**
     * The size a Recorder built for a quality and shape settles on, on a camera: see
     * {@link #getVideoSize}, which asks it of the active camera. A lens switch during a recording
     * asks it of both cameras, since the recording keeps its Recorder.
     *
     * @param aspectRatio CameraX's name for the shape the Recorder is built in
     */
    @MainThread
    @Nullable
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private Size videoSizeOn(@NonNull CameraInfo info, @NonNull CameraView.Quality quality,
            int aspectRatio) {
        Quality chosen = videoQualityOn(info, quality, aspectRatio);
        return chosen == null ? null : videoSizeOf(info, chosen, aspectRatio);
    }

    /**
     * The quality a Recorder built for this quality and shape records at on this camera: the
     * first its selector tries that the camera records, at a size it has in that shape. Null for
     * none.
     */
    @Nullable
    private Quality videoQualityOn(@NonNull CameraInfo info,
            @NonNull CameraView.Quality quality, int aspectRatio) {
        VideoCapabilities capabilities = CameraInfoAnswers.videoCapabilities(info);
        DynamicRange range = getTimeLapseSpeed() > 1 ? DynamicRange.SDR : recordingRange(info);
        List<Quality> supported = capabilities.getSupportedQualities(range);
        List<Quality> order = selectorOrder(mBesideOthers
                ? Collections.singletonList(Quality.FHD)
                : videoQualityPriority(quality));
        for (Quality candidate : order) {
            if (supported.contains(candidate)
                    && videoSizeOf(info, candidate, aspectRatio) != null) {
                return candidate;
            }
        }
        return null;
    }

    /** The size a Recorder records a quality at on this camera, in a shape, or null for none. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private static Size videoSizeOf(@NonNull CameraInfo info, @NonNull Quality quality,
            int aspectRatio) {
        if (aspectRatio == AspectRatio.RATIO_4_3) {
            StreamConfigurationMap map = CameraInfoAnswers.camera2(info).getCameraCharacteristic(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map == null ? null : map.getOutputSizes(SurfaceTexture.class);
            return sizes == null ? null : largestFourByThree(sizes, quality);
        }
        return QualitySelector.getResolution(info, quality);
    }

    /**
     * The qualities a selector from {@code priorities} tries, in order: those, then, as
     * {@link FallbackStrategy#lowerQualityOrHigherThan} the last of them, each lower one and then
     * each higher one.
     */
    @NonNull
    @VisibleForTesting
    static List<Quality> selectorOrder(@NonNull List<Quality> priorities) {
        List<Quality> all =
                Arrays.asList(Quality.UHD, Quality.QHD, Quality.FHD, Quality.HD, Quality.SD);
        List<Quality> order = new ArrayList<>(priorities);
        int lowest = all.indexOf(priorities.get(priorities.size() - 1));
        for (int i = lowest + 1; i < all.size(); i++) {
            if (!order.contains(all.get(i))) order.add(all.get(i));
        }
        for (int i = lowest - 1; i >= 0; i--) {
            if (!order.contains(all.get(i))) order.add(all.get(i));
        }
        return order;
    }

    /**
     * The camera's largest 4:3 size whose height is in a quality's span, as CameraX groups sizes
     * by quality for each shape, or null where it has none.
     */
    @Nullable
    private static Size largestFourByThree(@NonNull Size[] sizes, @NonNull Quality quality) {
        int low;
        int high;
        if (quality == Quality.UHD) {
            low = 2160;
            high = 4319;
        } else if (quality == Quality.QHD) {
            low = 1440;
            high = 2159;
        } else if (quality == Quality.FHD) {
            low = 1080;
            high = 1439;
        } else if (quality == Quality.HD) {
            low = 720;
            high = 1079;
        } else {
            low = 241;
            high = 719;
        }
        Size best = null;
        for (Size size : sizes) {
            int longSide = Math.max(size.getWidth(), size.getHeight());
            int shortSide = Math.min(size.getWidth(), size.getHeight());
            if (shortSide < low || shortSide > high || longSide * 3 != shortSide * 4) continue;
            if (best == null || longSide * shortSide > best.getWidth() * best.getHeight()) {
                best = size;
            }
        }
        return best;
    }

    @NonNull private QualitySelector createQualitySelector() {
        List<Quality> priorities = videoQualityPriority(getQuality());
        Quality lowestPreference = priorities.get(priorities.size() - 1);
        return QualitySelector.fromOrderedList(priorities, FallbackStrategy.lowerQualityOrHigherThan(lowestPreference));
    }

    @NonNull static List<Quality> videoQualityPriority(@NonNull CameraView.Quality quality) {
        List<Quality> qualities = new ArrayList<>();
        switch (quality) {
            case MAX:
                qualities.add(Quality.UHD);
                qualities.add(Quality.FHD);
                qualities.add(Quality.HD);
                qualities.add(Quality.SD);
                break;
            case HIGH:
                qualities.add(Quality.FHD);
                qualities.add(Quality.HD);
                qualities.add(Quality.SD);
                break;
            case MEDIUM:
                qualities.add(Quality.HD);
                qualities.add(Quality.SD);
                break;
            case LOW:
                qualities.add(Quality.SD);
                break;
        }
        return qualities;
    }

    @SuppressLint("MissingPermission")
    private boolean reconcileUseCases(boolean reportFailure) {
        if (mDestroyed) return false;
        if (!mOpenRequested || mPaused) return false;
        if (!isHostActive()) {
            mState = State.SUSPENDED;
            return false;
        }
        ProcessCameraProvider provider = mCameraProvider;
        if (provider == null) {
            mState = State.WAITING_FOR_PROVIDER;
            return false;
        }
        if (isRecordingUnderWay() && !mBindingUnderRecording) return true;
        // Before anything is let go, so a view that waits keeps streaming what it has.
        if (isHeldByRecordingBeside()) return holdBind(reportFailure);
        mBindHeld = false;
        mBindHeldReportsFailure = false;
        fallBackToALensThereIs(provider);
        long generation = ++mGeneration;
        mState = State.BINDING;
        CameraSelector selector = getCameraSelector();
        boolean throughPhotoMode = mBindsOwnPhotoMode;
        try {
            if (!provider.hasCamera(selector)) throw new IllegalStateException("No camera matches the requested lens facing");
            CameraInfo cameraInfo = provider.getCameraInfo(selector);
            mBindingLensId = lensIdFor(cameraInfo);
            claimCamera(provider, cameraInfo);
            if (isHeldByRecordingBeside()) {
                // A first bind beside a view already recording, which has nothing to let go.
                return holdBind(reportFailure);
            }
            mSensorOrientation = cameraInfo.getSensorRotationDegrees();
            CameraXSlowMotion.Choice slowMotion = mSlowMotion;
            VideoCapture<Recorder> videoCapture = mVideoCapture;
            if (slowMotion != null && videoCapture != null && Build.VERSION.SDK_INT >= 23) {
                return bindSlowMotion(provider, selector, cameraInfo, generation, videoCapture,
                        slowMotion);
            }
            DynamicRange hdrPreviewRange = hdrPreviewRange(cameraInfo);
            // A still output is wanted alongside a recording, not instead of it: that is the
            // combination a camera app's video-snapshot button uses. Analysis is bound beside the
            // still, which every camera can hold with a preview, and beside a recording too, since
            // a replaced background is drawn into the recording from the masks it makes.
            boolean analyzing = mFrameAnalyzer != null;
            // Frame analysis takes the analysis slot whenever the module's own analysis leaves it
            // free, beside a recording too.
            FrameStream.FrameSurfaceProvider analyzedStream =
                    analyzing ? null : streamToAnalyze(streamsToBind());
            Preview displayPreview =
                    createDisplayPreview(generation, cameraInfo, true, hdrPreviewRange);
            Map<VideoRecorder.SurfaceProvider, Preview> streamPreviews =
                    createStreamPreviews(generation, hdrPreviewRange != null, analyzedStream);
            // Before the still, which is built as a JPEG whenever frames are drawn.
            boolean drawing = prepareFrameEffect(!streamPreviews.isEmpty());
            // Beside a recording, the still is the one the recording would have had without frame
            // analysis, which joins it only where the camera holds both (below).
            boolean streamAnalyzing = analyzedStream != null && mVideoCapture == null;
            ImageCapture imageCapture = createImageCapture(cameraInfo, drawing,
                    analyzing || streamAnalyzing, mVideoCapture != null, throughPhotoMode);
            ImageAnalysis imageAnalysis = analyzing ? createImageAnalysis() : null;
            StreamAnalysis streamAnalysis = analyzedStream == null
                    ? null : createStreamAnalysis(analyzedStream, cameraInfo);
            List<UseCase> requested = new ArrayList<>();
            requested.add(displayPreview);
            if (mVideoCapture != null) requested.add(mVideoCapture);
            requested.add(imageCapture);
            if (imageAnalysis != null) requested.add(imageAnalysis);
            if (streamAnalyzing) requested.add(streamAnalysis.useCase);
            requested.addAll(streamPreviews.values());
            // A third stream only beside a still and nothing else: a custom stream already holds
            // the slot, and a drawn frame or a recording has its own pipeline.
            Preview motionPreview = imageCapture != null && mVideoCapture == null && !drawing
                    && !drawsOwnRecording() && streamPreviews.isEmpty()
                    ? createMotionPreview(generation) : null;
            if (motionPreview != null) requested.add(motionPreview);
            if (mBesideOthers) {
                // Beside another camera there is room for the preview and one output: the
                // recording while there is one, the still otherwise.
                requested.clear();
                requested.add(displayPreview);
                if (mVideoCapture != null) {
                    requested.add(mVideoCapture);
                    imageCapture = null;
                } else {
                    requested.add(imageCapture);
                }
                imageAnalysis = null;
                if (streamAnalysis != null) {
                    streamAnalysis.stop();
                    streamAnalysis = null;
                }
                streamAnalyzing = false;
                motionPreview = null;
                streamPreviews.clear();
            }

            // Each set of use cases is asked about once: an answer takes CameraX tens of
            // milliseconds, about 45 on a Pixel 6 Pro, and a recording starts only once its bind
            // is done.
            Combinations combinations = new AskedOnce(
                    useCases -> cameraInfo.isSessionConfigSupported(createSessionConfig(useCases)));

            // An HDR viewfinder is worth less than any of the outputs, so where the camera cannot
            // stream one beside them it is the part that gives way: the preview is left
            // unspecified, which matches whatever the outputs settle on.
            if (hdrPreviewRange != null && !combinations.holds(requested)) {
                Log.d(TAG, "This camera cannot stream an HDR preview beside its other outputs");
                hdrPreviewRange = null;
                requested.removeAll(streamPreviews.values());
                displayPreview = createDisplayPreview(generation, cameraInfo, true, null);
                requested.set(0, displayPreview);
                streamPreviews = createStreamPreviews(generation, false, analyzedStream);
                requested.addAll(streamPreviews.values());
            }

            // A preview, a still and analysis are guaranteed together, but not beside a stream
            // as well. Asked for more than it can hold, the bind fails and takes the analysis
            // with it, so the still is the part that gives way, as it does to a recording.
            if ((imageAnalysis != null || streamAnalyzing) && !streamPreviews.isEmpty()
                    && !mBesideOthers && !combinations.holds(requested)) {
                Log.d(TAG, "This camera cannot take a picture while it analyzes a stream");
                requested.remove(imageCapture);
                imageCapture = null;
            }

            if (mVideoCapture != null) {
                RecordingFit fit = fitBesideRecording(requested, imageCapture,
                        streamAnalysis == null ? null : streamAnalysis.useCase, imageAnalysis,
                        combinations);
                if (imageCapture != null && !fit.still) {
                    Log.d(TAG, "This camera cannot take a picture while recording");
                    imageCapture = null;
                }
                if (streamAnalysis != null && !fit.streamAnalysis) {
                    Log.d(TAG, "This camera cannot analyze frames while recording");
                    streamAnalysis.stop();
                    streamAnalysis = null;
                }
                if (imageAnalysis != null && !fit.imageAnalysis) {
                    Log.d(TAG, "This camera cannot analyze frames while recording");
                    imageAnalysis = null;
                }
            }
            mSnapshotWhileRecording = mVideoCapture != null
                    ? imageCapture != null
                    : imageCapture != null && canSnapshotWhileRecording(cameraInfo,
                            displayPreview, drawing, streamPreviews.values());
            if (!streamPreviews.isEmpty()
                    && !provider.getCameraInfo(selector).isSessionConfigSupported(createSessionConfig(requested))) {
                if (isStabilizationEnabled()) {
                    displayPreview =
                            createDisplayPreview(generation, cameraInfo, false, hdrPreviewRange);
                    requested.set(0, displayPreview);
                    Log.w(TAG, "Preview stabilization is unavailable while a custom stream is attached");
                }
                if (!provider.getCameraInfo(selector)
                        .isSessionConfigSupported(createSessionConfig(requested))) {
                    // Some CameraX backends report false for a second Preview even though the real
                    // bind succeeds. Keep this as diagnostics and let the atomic bind decide.
                    Log.w(TAG, "CameraX could not preflight the requested streaming combination");
                }
            }
            // The range the recording was built with, which through an effect can be SDR where
            // the camera's own would be HDR.
            boolean tenBit = hdrPreviewRange != null || (mVideoCapture != null
                    && mVideoCapture.getDynamicRange().getEncoding()
                            != DynamicRange.ENCODING_SDR);
            CameraView.ColorSpace colorSpace = sessionColorSpace(cameraInfo, tenBit);
            unbindCurrentUseCases();
            // Before the effect it is drawn by can be let go, and before the next lens's frames.
            endCopy();
            CameraXFrameAnalyzer analyzer = mFrameAnalyzer;
            if (imageAnalysis != null && analyzer != null) {
                // After unbinding, so no frame from the last lens arrives labelled as this one's.
                analyzer.setMirrored(mFrontFacing);
            }
            // After unbinding, so that an effect being let go is not closing outputs CameraX is
            // still drawing into, and before binding, because the group carries the effects.
            List<CameraEffect> effects = reconcileEffects(drawing);
            if (mFrameEffect != null) {
                // The camera streams HLG into the effect for an HLG preview or recording, and the
                // one output the two share is drawn in HLG to match.
                mFrameEffect.setHlgOutput(drawing && ((hdrPreviewRange != null
                        && hdrPreviewRange.getEncoding() == DynamicRange.ENCODING_HLG)
                        || (mVideoCapture != null && mVideoCapture.getDynamicRange().getEncoding()
                                == DynamicRange.ENCODING_HLG)));
            }
            Camera camera;
            try {
                camera = bindAtomically(selector, requested, effects, colorSpace);
            } catch (IllegalArgumentException | IllegalStateException refused) {
                if (mTakingInStreams) {
                    // A bind refused under a persistent recording can leave CameraX feeding it
                    // nothing more, whatever is bound next, so nothing is bound again under it:
                    // the caller ends the recording with what it has. The bind is the one before
                    // it with an effect on the preview, which shares no stream, so this is a
                    // camera refusing the same streams it held a moment before.
                    Log.w(TAG, "The camera would not bind the effect beside the recording",
                            refused);
                    return false;
                }
                if (mVideoCapture != null && imageAnalysis != null) {
                    // The preflight can pass a set the bind then refuses, and a refused bind loses
                    // the recording, which matters more than the analysis beside it.
                    Log.w(TAG, "The camera will not analyze frames beside a recording", refused);
                    requested.remove(imageAnalysis);
                    imageAnalysis = null;
                } else if (streamAnalysis != null && mVideoCapture != null) {
                    // The preflight can pass a set the bind then refuses, and a refused bind
                    // loses the recording, which matters more than the frames beside it.
                    Log.w(TAG, "The camera will not analyze frames beside a recording", refused);
                    requested.remove(streamAnalysis.useCase);
                    streamAnalysis.stop();
                    streamAnalysis = null;
                } else if (motionPreview != null) {
                    // Nothing promises a third stream beside a still, and pictures matter more
                    // than their clips.
                    Log.w(TAG, "The camera will not feed a motion photo beside its preview and"
                            + " still, so pictures are taken without clips", refused);
                    mMotionPhotoRefusals.add(mFrontFacing);
                    requested.remove(motionPreview);
                } else {
                    throw refused;
                }
                camera = bindAtomically(selector, requested, effects, colorSpace);
            }
            if (generation != mGeneration || !mOpenRequested || mPaused) {
                if (mBoundSessionConfig != null) {
                    provider.unbind(mBoundSessionConfig);
                    mBoundSessionConfig = null;
                } else if (!ConcurrentBinding.isMember(mMember)) {
                    // Bound beside another view, the next bind unbinds everything anyway, and
                    // CameraX refuses to unbind less.
                    provider.unbind(requested.toArray(new UseCase[0]));
                }
                return false;
            }
            mPreview = displayPreview;
            mImageCapture = imageCapture;
            mImageAnalysis = imageAnalysis;
            mStreamAnalysis = streamAnalysis;
            // The size the use cases were resolved for, so a layout that settles at it doesn't
            // bind them again, handing the camera to any view beside this one in between.
            if (getWidth() > 0 && getHeight() > 0) {
                mRatioPending = false;
                mMainHandler.removeCallbacks(mRatioFallback);
                mLastWidth = getWidth();
                mLastHeight = getHeight();
            }
            mBoundStreamPreviews.clear();
            mBoundStreamPreviews.putAll(streamPreviews);
            mBoundUseCases.clear();
            mBoundUseCases.addAll(requested);
            mActiveCamera = camera;
            updateFrameEffectOrientation();
            observeCameraState(camera);
            // A stream attached during the recording is copied from what this bind gives frames to.
            if (isRecordingUnderWay()) copyIntoStream();
            mState = mVideoCapture == null ? State.OPEN : State.BINDING;
            publishSnapshot();
            // Bound, which is the first moment a capture can succeed.
            onCameraReady();
            // A new bind starts at 1x, and a new lens may not reach the zoom asked for.
            mConfirmedZoomRatio = 1f;
            applyZoomOnMainThread();
            if (mRequestedExposureCompensation != 0) {
                setExposureCompensationOnMainThread(mRequestedExposureCompensation);
            }
            startSettling();
            if (isTorchEnabled() && !isPhotoModeOn()) setTorchEnabledOnMainThread(true);
            if (isLowLightBoostEnabled() && !isPhotoModeOn()) {
                setLowLightBoostEnabledOnMainThread(true);
            }
            askAheadInPhotoMode(provider);
            return true;
        } catch (CameraInfoUnavailableException | IllegalArgumentException | IllegalStateException
                | UnsupportedOperationException error) {
            unbindCurrentUseCases();
            mState = State.ERROR;
            Log.e(TAG, "Unable to bind CameraX use cases", error);
            if (mBesideOthers || OpenCameras.hasCompany(mHolder)) {
                // A concurrent bind that failed unbound the other view too; letting this camera
                // go leaves that one alone, and it binds again by itself.
                letCameraGo();
            }
            if (reportFailure) onCameraError(error);
            return false;
        }
    }

    /**
     * Records this view's camera in the process-wide record, which says whether it binds beside
     * another view's, within the concurrent sizes, or as it always has.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void claimCamera(@NonNull ProcessCameraProvider provider,
            @NonNull CameraInfo cameraInfo) {
        String cameraId;
        try {
            cameraId = CameraInfoAnswers.camera2(cameraInfo).getCameraId();
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Camera cannot say which it is, so it opens as it always has", error);
            return;
        }
        mBesideOthers = OpenCameras.claim(mHolder, cameraId, concurrentCameraIds(provider))
                == OpenCameras.BESIDE;
        if (!mBesideOthers) {
            ConcurrentBinding.forget(mMember);
            // CameraX binds no camera alone while cameras are bound together.
            ConcurrentBinding.releaseLeftovers(provider);
        }
    }

    /**
     * Whether a recording runs on a camera bound together with this one, or about to be, so that
     * this one cannot bind again until it ends.
     */
    @MainThread
    private boolean isHeldByRecordingBeside() {
        return (mBesideOthers || ConcurrentBinding.isMember(mMember))
                && ConcurrentBinding.isRecordingBeside(mMember);
    }

    /**
     * Puts off a bind until the recording beside this camera ends, since binding together
     * unbinds both cameras. Like a bind asked for during this view's own recording, it counts as
     * done and happens once the recording ends.
     */
    @MainThread
    private boolean holdBind(boolean reportFailure) {
        Log.d(TAG, "Binding once the recording beside this camera ends");
        mBindHeld = true;
        mBindHeldReportsFailure |= reportFailure;
        ConcurrentBinding.await(mMember);
        return true;
    }

    /** Binds what was put off while the view beside this one recorded. */
    @MainThread
    private void bindHeld() {
        if (!mBindHeld) return;
        boolean reportFailure = mBindHeldReportsFailure;
        if (mOpenRequested && !isRecordingUnderWay() && !mPaused) {
            reconcileUseCases(reportFailure);
        }
    }

    /** The sets of cameras CameraX can bind together, by camera2 id. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @NonNull
    private static List<List<String>> concurrentCameraIds(@NonNull ProcessCameraProvider provider) {
        List<List<String>> sets = new ArrayList<>();
        try {
            for (List<CameraInfo> infos : provider.getAvailableConcurrentCameraInfos()) {
                List<String> ids = new ArrayList<>();
                for (CameraInfo info : infos) {
                    ids.add(CameraInfoAnswers.camera2(info).getCameraId());
                }
                sets.add(ids);
            }
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Unable to ask which cameras can stream together", error);
        }
        return sets;
    }

    /** Takes the camera another view's concurrent bind made for this one. */
    @MainThread
    private void adoptReboundCamera(@NonNull Camera camera) {
        mActiveCamera = camera;
        updateFrameEffectOrientation();
        observeCameraState(camera);
        publishSnapshot();
        mConfirmedZoomRatio = 1f;
        applyZoomOnMainThread();
    }

    /**
     * Whether this view still has its camera, or is binding it: asked to be open, on screen in a
     * started host, and not failed. A view taken off screen, stopped or failed has let its
     * camera go, whether or not anyone closed it.
     */
    @MainThread
    private boolean holdsCamera() {
        return mOpenRequested && !mDestroyed && isHostActive() && mState != State.ERROR;
    }

    /** Takes this view's camera off the process-wide record. */
    @MainThread
    private void letCameraGo() {
        ProcessCameraProvider provider = mCameraProvider;
        if (provider != null && ConcurrentBinding.isMember(mMember)) {
            try {
                ConcurrentBinding.leave(provider, mMember);
            } catch (RuntimeException error) {
                Log.w(TAG, "Unable to unbind the cameras bound together", error);
            }
        }
        ConcurrentBinding.forget(mMember);
        mBesideOthers = false;
        mBindHeld = false;
        mBindHeldReportsFailure = false;
        OpenCameras.release(mHolder);
    }

    /**
     * Binds a slow-motion recording: the preview and the recording alone, as a session of their
     * own, because the frame rate and the slowdown belong to the session rather than to either
     * use case.
     *
     * <p>Asked of the camera before anything is unbound, so that a refusal leaves the camera as it
     * was. No effect, view port or still: the session takes none of them.</p>
     *
     * @return whether the session is bound
     */
    @RequiresApi(23)
    private boolean bindSlowMotion(@NonNull ProcessCameraProvider provider,
            @NonNull CameraSelector selector, @NonNull CameraInfo cameraInfo, long generation,
            @NonNull VideoCapture<Recorder> videoCapture,
            @NonNull CameraXSlowMotion.Choice slowMotion) {
        // Bare but for its rotation: the session refuses a preview with a resolution, an aspect
        // ratio or a frame rate of its own.
        Preview preview = new Preview.Builder().setTargetRotation(getTargetRotation()).build();
        setDisplaySurfaceProvider(preview, generation);
        SessionConfig session = CameraXSlowMotion.sessionConfig(
                videoCapture, preview, slowMotion.mFrameRateRange);
        if (!cameraInfo.isSessionConfigSupported(session)) {
            Log.w(TAG, "CameraX will not record slow motion at " + slowMotion.mFrameRateRange
                    + " at " + slowMotion.mQuality);
            return false;
        }
        unbindCurrentUseCases();
        reconcileFrameEffect(false);
        Camera camera = provider.bindToLifecycle(this, selector, session);
        mBoundSessionConfig = session;
        if (generation != mGeneration || !mOpenRequested || mPaused) {
            unbindCurrentUseCases();
            return false;
        }
        mPreview = preview;
        mImageCapture = null;
        mImageAnalysis = null;
        mSnapshotWhileRecording = false;
        mBoundUseCases.add(preview);
        mBoundUseCases.add(videoCapture);
        mActiveCamera = camera;
        observeCameraState(camera);
        mState = State.BINDING;
        publishSnapshot();
        // The bare preview carries no capture callback to say when the camera begins capturing
        // for it, so it counts as streaming once bound.
        mStreamingGeneration = generation;
        onCameraReady();
        mConfirmedZoomRatio = 1f;
        applyZoomOnMainThread();
        if (mRequestedExposureCompensation != 0) {
            setExposureCompensationOnMainThread(mRequestedExposureCompensation);
        }
        startSettling();
        return true;
    }

    /**
     * How to record slow motion at a frame rate on the active lens, or null where it cannot be.
     */
    @Nullable private CameraXSlowMotion.Choice slowMotionFor(int frameRate) {
        ProcessCameraProvider provider = mCameraProvider;
        Map<Quality, Set<Range<Integer>>> ranges = slowMotionRanges();
        if (ranges.isEmpty() || provider == null || Build.VERSION.SDK_INT < 23) {
            return null;
        }
        try {
            return CameraXSlowMotion.choose(ranges, frameRate, getQuality());
        } catch (IllegalArgumentException | IllegalStateException error) {
            Log.w(TAG, "CameraX could not choose how to record slow motion", error);
            return null;
        }
    }

    /**
     * What the active lens records slow motion at; empty where it cannot.
     *
     * <p>Nothing from a front camera: see {@link Camera2Module#getSupportedSlowMotionFrameRates}.
     * </p>
     */
    @NonNull private Map<Quality, Set<Range<Integer>>> slowMotionRanges() {
        ProcessCameraProvider provider = mCameraProvider;
        if (Build.VERSION.SDK_INT < 23 || mFrontFacing || provider == null) {
            return Collections.emptyMap();
        }
        Map<Quality, Set<Range<Integer>>> ranges = mSlowMotionRanges;
        if (ranges != null) {
            return ranges;
        }
        try {
            ranges = CameraXSlowMotion.rangesByQuality(
                    provider.getCameraInfo(selectorFor(CameraSelector.LENS_FACING_BACK)));
        } catch (IllegalArgumentException | IllegalStateException error) {
            Log.w(TAG, "CameraX has no back camera to ask about slow motion", error);
            return Collections.emptyMap();
        }
        mSlowMotionRanges = ranges;
        return ranges;
    }

    /** The frame rates the active camera holds steady, slowest first. */
    @MainThread
    @NonNull
    @Override
    public List<Integer> getSupportedVideoFrameRates() {
        if (mActiveCamera == null) {
            return Collections.emptyList();
        }
        List<int[]> bounds = new ArrayList<>();
        for (Range<Integer> range : mActiveCamera.getCameraInfo().getSupportedFrameRateRanges()) {
            bounds.add(new int[] {range.getLower(), range.getUpper()});
        }
        return VideoFormats.fixedFrameRates(bounds);
    }

    /**
     * The rates CameraX records slow motion at, and those the camera2 backend does from this
     * camera, which the view hands it for such a recording.
     */
    @NonNull @Override public List<Integer> getSupportedSlowMotionFrameRates() {
        Set<Integer> rates = new TreeSet<>(ownSlowMotionFrameRates());
        rates.addAll(Camera2Module.slowMotionFrameRates(activeCharacteristics()));
        return new ArrayList<>(rates);
    }

    /** The rates CameraX itself records slow motion at on the active camera. */
    @NonNull private List<Integer> ownSlowMotionFrameRates() {
        Map<Quality, Set<Range<Integer>>> ranges = slowMotionRanges();
        return ranges.isEmpty() || Build.VERSION.SDK_INT < 23
                ? Collections.emptyList() : CameraXSlowMotion.frameRates(ranges);
    }

    /** The active camera's characteristics, or null where none is bound or they aren't in. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable private CameraCharacteristics activeCharacteristics() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return null;
        }
        try {
            return characteristicsOf(CameraInfoAnswers.camera2(camera.getCameraInfo()).getCameraId());
        } catch (IllegalArgumentException | IllegalStateException e) {
            return null;
        }
    }

    /**
     * Whether the camera2 backend records log from the active camera, with nothing of the app's
     * drawing the frames: CameraX can't, as its effects hand the library SDR frames.
     */
    private boolean recordsLogThroughCamera2() {
        FrameRenderer renderer = getFrameRenderer();
        return (renderer == null || renderer instanceof HdrFrameRenderer)
                && getCameraTextureProvider() == null && !mGlUnavailable
                && Camera2Module.recordsLog(activeCharacteristics());
    }

    /**
     * Slow motion at a rate CameraX doesn't record on this camera and the camera2 backend does,
     * or that the camera2 backend records from a faster session, or log: the view hands the
     * camera to that backend for them.
     */
    @MainThread
    @Override
    public boolean wantsCamera2Route() {
        int slowMotion = getSlowMotionFrameRate();
        if (slowMotion > 0) {
            CameraCharacteristics camera = activeCharacteristics();
            // CameraX batches its high-speed requests as camera2 does, so a rate that camera2
            // records from a faster session would jerk through CameraX's own.
            return Camera2Module.slowMotionFrameRates(camera).contains(slowMotion)
                    && (!ownSlowMotionFrameRates().contains(slowMotion)
                            || Camera2Module.slowMotionDropsFrames(camera, slowMotion,
                                    getQuality()));
        }
        return getDynamicRange() == CameraView.DynamicRange.LOG && recordsLogThroughCamera2();
    }

    /**
     * @param colorSpace the colour space to name to the session, or null to leave it as it is
     */
    @MainThread
    @NonNull private Camera bindAtomically(@NonNull CameraSelector selector,
            @NonNull List<UseCase> useCases, @NonNull List<CameraEffect> effects,
            @Nullable CameraView.ColorSpace colorSpace) {
        mBoundSessionConfig = null;
        if (colorSpace != null && Build.VERSION.SDK_INT >= 34) {
            return bindWithColorSpace(selector, useCases, effects, colorSpace);
        }
        int width = getWidth();
        int height = getHeight();
        boolean hasViewPort = matchesViewShape() && width > 0 && height > 0;
        UseCaseGroup.Builder group = new UseCaseGroup.Builder();
        if (hasViewPort) group.setViewPort(createViewPort(width, height));
        for (UseCase useCase : useCases) group.addUseCase(useCase);
        for (CameraEffect effect : effects) group.addEffect(effect);
        UseCaseGroup built = group.build();
        if (mBesideOthers) {
            return ConcurrentBinding.bind(mCameraProvider, mMember, selector, built);
        }
        if (!hasViewPort && effects.isEmpty()) {
            return mCameraProvider.bindToLifecycle(this, selector, useCases.toArray(new UseCase[0]));
        }
        // An effect only reaches the camera through a UseCaseGroup, so a bind that carries one
        // goes this way whether or not there is a view port to set.
        return mCameraProvider.bindToLifecycle(this, selector, built);
    }

    /**
     * Binds through a SessionConfig, which is the one way to name a colour space to CameraX's
     * session. Every other bind stays on the use case list it has always used.
     */
    @RequiresApi(34)
    @MainThread
    @NonNull private Camera bindWithColorSpace(@NonNull CameraSelector selector,
            @NonNull List<UseCase> useCases, @NonNull List<CameraEffect> effects,
            @NonNull CameraView.ColorSpace colorSpace) {
        SessionConfig.Builder builder = new SessionConfig.Builder(useCases);
        int width = getWidth();
        int height = getHeight();
        if (matchesViewShape() && width > 0 && height > 0) {
            builder.setViewPort(createViewPort(width, height));
        }
        for (CameraEffect effect : effects) builder.addEffect(effect);
        builder.setInterop(new SessionConfigCamera2Configurator(interop -> {
            interop.setColorSpace(Camera2Module.namedColorSpace(colorSpace));
            return Unit.INSTANCE;
        }));
        SessionConfig sessionConfig = builder.build();
        Camera camera = mCameraProvider.bindToLifecycle(this, selector, sessionConfig);
        mBoundSessionConfig = sessionConfig;
        return camera;
    }

    @Override public boolean isFrameEffectSupported() {
        return !mGlUnavailable;
    }

    @Override public void setFrameRenderer(@Nullable FrameRenderer renderer) {
        super.setFrameRenderer(renderer);
        runOnMainThread(this::applyFrameEffect);
    }

    @Override public void setCameraTextureProvider(@Nullable CameraTextureProvider provider) {
        super.setCameraTextureProvider(provider);
        runOnMainThread(this::applyFrameEffect);
    }

    /**
     * Brings the effect into line with what the caller has asked for.
     *
     * <p>Rebinds only when it has to. Changing what draws is a field on a renderer that is already
     * running, and rebinding for it would drop frames and restart the context for nothing;
     * changing whether frames go through GL at all, or whose texture they go through, is a
     * different pipeline and does need one.</p>
     */
    private void applyFrameEffect() {
        if (mDestroyed) return;
        FrameRenderer renderer = getDrawingRenderer();
        CameraTextureProvider textureProvider = getDrawingTextureProvider();
        FrameEffect effect = mFrameEffect;
        boolean wanted = renderer != null || textureProvider != null;
        if (effect != null && wanted && effect.usesTextureFrom(textureProvider)) {
            effect.setFrameRenderer(renderer);
            if (effect.isHdrInputAllowed() != effectCouldDrawHdr()) {
                // While HDR is on, a caller's renderer is drawn from SDR frames and the library's
                // own from HLG ones, so the bind sets this effect aside for a new one.
                reconcileUseCases(false);
            }
            return;
        }
        if (effect == null && !wanted) {
            return;
        }
        releaseFrameEffect();
        reconcileUseCases(false);
    }

    /**
     * Creates the effect, once, for as long as a caller wants frames drawn.
     *
     * <p>Nothing goes through GL until somebody asks. An effect makes CameraX share one camera
     * stream between the preview and the recording and draw every frame of it, and a still is
     * drawn after it is taken, so a library that did it unasked would be charging every app for a
     * feature most of them never use.</p>
     */
    private void ensureFrameEffect() {
        if (mFrameEffect != null || mGlUnavailable) return;
        FrameRenderer renderer = getDrawingRenderer();
        CameraTextureProvider textureProvider = getDrawingTextureProvider();
        if (renderer == null && textureProvider == null) return;
        AtomicReference<FrameEffect> created = new AtomicReference<>();
        mFrameEffect = FrameEffect.create(FrameEffect.TARGETS, mMainExecutor, renderer,
                textureProvider, mLensGeometry, effectCouldDrawHdr(),
                error -> onFrameEffectFailed(created.get(), error));
        created.set(mFrameEffect);
        if (mFrameEffect == null) {
            // The renderer logged why. The camera goes on being bound without an effect, which is
            // a camera that works and an effect that does not, rather than no camera at all.
            Log.w(TAG, "Showing the camera without effects; this device will not give us GL");
            mGlUnavailable = true;
        }
    }

    /**
     * Whether an effect can be part of a bind that also carries a custom stream, which it cannot.
     *
     * <p>A custom stream needs a second Preview, and CameraX picks the use cases an effect applies
     * to by target type - it cannot tell two Previews apart. The effect gives way, because the
     * stream was asked for on purpose where an effect may only be decorating.</p>
     */
    static boolean canBindFrameEffect(boolean hasCustomStream) {
        return !hasCustomStream;
    }

    /**
     * The effects to bind with, bringing them up or letting them go so that they match.
     *
     * <p>Outside a recording that is the caller's effect, if any. A time-lapse needs an effect on
     * the recording alone, so that the preview keeps every frame while the recording keeps one in
     * many. With the caller's effect running, the recording is drawn on its thread and through its
     * renderer, and the caller's effect covers the preview alone; without it, the recording gets a
     * render thread of its own with nothing to draw but the camera frame. Any other recording
     * through the caller's effect is drawn the same way: see
     * {@link #drawsRecordingFromItsOwnStream}.</p>
     *
     * <p>Any other recording CameraX would draw through its own processor is drawn through a
     * render thread of ours instead: see {@link #routesRecordingThroughHost}.</p>
     */
    @NonNull private List<CameraEffect> reconcileEffects(boolean drawing) {
        CameraEffect pipeline = reconcileFrameEffect(drawing);
        if (!drawsOwnRecording()) {
            releaseTimeLapseHost();
            FrameEffect pipelineEffect = pipeline != null ? mFrameEffect : null;
            if (pipelineEffect != null) {
                releaseRecordingHost();
                releaseCopyHost();
                framesFrom(pipelineEffect, false);
                if (drawsRecordingFromItsOwnStream()) {
                    return Arrays.asList(pipelineEffect.forPreview(),
                            pipelineEffect.startRecordingStream(null));
                }
                pipelineEffect.stopRecordingStream();
                return Collections.singletonList(pipeline);
            }
            FrameEffect host = routesRecordingThroughHost() ? ensureRecordingHost() : null;
            if (host == null) {
                releaseRecordingHost();
                // Frames to copy for a stream attached during the recording come from an effect
                // on the preview, where nothing else of ours gets them.
                FrameEffect copyHost =
                        mGlFeed != null && mVideoCapture != null ? ensureCopyHost() : null;
                if (copyHost == null) {
                    releaseCopyHost();
                    framesFrom(null, false);
                    return Collections.emptyList();
                }
                framesFrom(copyHost, false);
                return Collections.singletonList(copyHost);
            }
            releaseCopyHost();
            framesFrom(host, false);
            return Collections.singletonList(host);
        }
        // A time-lapse is drawn into our own encoder from the preview's stream, by the effect on
        // the preview: see mOwnRecording.
        releaseRecordingHost();
        releaseCopyHost();
        FrameEffect pipelineEffect = pipeline != null ? mFrameEffect : null;
        if (pipelineEffect != null) {
            releaseTimeLapseHost();
            pipelineEffect.stopRecordingStream();
            framesFrom(pipelineEffect, false);
            return Collections.singletonList(pipeline);
        }
        FrameEffect host = ensureTimeLapseHost();
        if (host == null) {
            framesFrom(null, false);
            return Collections.emptyList();
        }
        framesFrom(host, false);
        return Collections.singletonList(host);
    }

    /** Says which effect the bind gives every frame of a stream to: see {@link #mFramesSource}. */
    @MainThread
    private void framesFrom(@Nullable FrameEffect source, boolean recordingStream) {
        mFramesSource = source;
        mFramesFromRecordingStream = source != null && recordingStream;
    }

    /**
     * Whether the recording being bound is drawn through the caller's renderer from a stream of
     * its own, beside the caller's effect on the preview, rather than through one effect on both.
     *
     * <p>CameraX shares one stream between the use cases one effect covers, and copies the effect's
     * output into each of them through a processor of its own. For a recording that processor
     * writes the encoder, and it closes the encoder's surface on its GL thread, which can stick
     * for good. The encoder and the microphone are then never let go, and later recordings in the
     * process get no sound or fail (#521, #635). Drawn from a stream of its own, the recording is
     * written by our processor, whose outputs are closed from the main thread. The renderer draws
     * the recording's frames as it draws the preview's, as it draws each output on the other
     * backends.</p>
     *
     * <p>An HDR recording stays on the shared output, which the caller's effect draws in HLG where
     * a stream of its own is drawn in SDR. So does one beside another camera, which binds the way
     * it always has.</p>
     */
    @MainThread
    private boolean drawsRecordingFromItsOwnStream() {
        VideoCapture<Recorder> videoCapture = mVideoCapture;
        return videoCapture != null && drawsRecordingFromItsOwnStream(mBesideOthers,
                videoCapture.getDynamicRange().getEncoding() == DynamicRange.ENCODING_SDR);
    }

    /**
     * {@link #drawsRecordingFromItsOwnStream()}, from what it rests on.
     *
     * @param besideOthers whether the camera is bound beside another one
     * @param sdr whether the recording is made in SDR
     */
    @VisibleForTesting
    static boolean drawsRecordingFromItsOwnStream(boolean besideOthers, boolean sdr) {
        return !besideOthers && sdr;
    }

    /**
     * Brings up the render thread a time-lapse is drawn by when no caller has asked for one, or
     * returns null where GL will not run.
     */
    @Nullable private FrameEffect ensureTimeLapseHost() {
        if (mTimeLapseHost == null && !mGlUnavailable) {
            // Never bound itself: only the time-lapse effect made from it is. Its failure is
            // never a late one of an effect let go, so it is reported as from no effect.
            mTimeLapseHost = FrameEffect.create(FrameEffect.TARGETS, mMainExecutor, null,
                    null, null /* geometrySource */, error -> onFrameEffectFailed(null, error));
            if (mTimeLapseHost == null) {
                mGlUnavailable = true;
            }
        }
        return mTimeLapseHost;
    }

    /** Lets go of whatever draws a recording from a stream of its own, once none is bound. */
    private void releaseRecordingStreams() {
        FrameEffect effect = mFrameEffect;
        if (effect != null) {
            effect.stopRecordingStream();
        }
        releaseTimeLapseHost();
    }

    private void releaseTimeLapseHost() {
        FrameEffect host = mTimeLapseHost;
        mTimeLapseHost = null;
        if (host != null) {
            host.release();
        }
    }

    /**
     * Whether the recording being bound is drawn through {@link #mRecordingHost}, rather than
     * through the processor CameraX adds of its own.
     *
     * <p>CameraX draws a recording through a GL processor of its own wherever it has to crop it
     * or mirror it, which is where a view port crops it to the view's shape, and on a front lens.
     * That processor closes a recording's output on its GL thread, and the thread can be stuck
     * there for good, swapping a frame into an encoder that takes no more. The encoder and the
     * microphone are then never let go, and later recordings in the process can get no sound
     * (#521). Our render thread's outputs are closed from the main thread, so a stuck frame holds
     * up nothing. Where only the recording needs drawing, CameraX then draws nothing itself, and
     * the recording costs the same one GL pass.</p>
     *
     * <p>Where CameraX shares one stream between the preview and the recording, as it does with
     * stabilization on a Galaxy S25 Ultra, its sharing node still draws both, so a recording drawn
     * through ours costs a second pass. That node's processor is the same one, writing straight
     * into the encoder where nothing of ours is bound, so the reason to draw through ours holds
     * there too. That it can stick the same way is inferred; it hasn't been seen to.</p>
     *
     * <p>An HDR recording stays on CameraX's processor, which draws every range the camera
     * streams, where ours draws HLG through the library's own renderers alone. So does one beside
     * another camera, which binds the way it always has.</p>
     */
    @MainThread
    private boolean routesRecordingThroughHost() {
        VideoCapture<Recorder> videoCapture = mVideoCapture;
        return videoCapture != null && routesRecordingThroughHost(mBesideOthers,
                videoCapture.getDynamicRange().getEncoding() == DynamicRange.ENCODING_SDR,
                mFrontFacing, hasViewPort());
    }

    /**
     * {@link #routesRecordingThroughHost()}, from what it rests on.
     *
     * @param besideOthers whether the camera is bound beside another one
     * @param sdr whether the recording is made in SDR
     * @param frontFacing whether the lens faces the user, which CameraX mirrors the recording for
     * @param viewPort whether a view port crops the recording to the view's shape
     */
    @VisibleForTesting
    static boolean routesRecordingThroughHost(boolean besideOthers, boolean sdr,
            boolean frontFacing, boolean viewPort) {
        return !besideOthers && sdr && (frontFacing || viewPort);
    }

    /** Whether a bind crops every output to the view's shape, through a view port. */
    @MainThread
    private boolean hasViewPort() {
        return matchesViewShape() && getWidth() > 0 && getHeight() > 0;
    }

    /**
     * Brings up the render thread a recording is drawn through in place of CameraX's own, or
     * returns null where GL will not run.
     */
    @MainThread
    @Nullable private FrameEffect ensureRecordingHost() {
        if (mRecordingHost == null && !mGlUnavailable) {
            // Named in its failure, because it is let go after every recording, and a surface
            // handed to it a moment before can be refused late.
            AtomicReference<FrameEffect> created = new AtomicReference<>();
            mRecordingHost = FrameEffect.create(CameraEffect.VIDEO_CAPTURE, mMainExecutor, null,
                    null, null /* geometrySource */,
                    error -> onFrameEffectFailed(created.get(), error));
            created.set(mRecordingHost);
            if (mRecordingHost == null) {
                mGlUnavailable = true;
            }
        }
        return mRecordingHost;
    }

    /** Lets go of the render thread a recording is drawn through, once no bind draws one. */
    @MainThread
    private void releaseRecordingHost() {
        FrameEffect host = mRecordingHost;
        mRecordingHost = null;
        if (host != null) {
            host.release();
        }
    }

    /**
     * Brings up the effect on the preview that frames for a stream attached during a recording
     * are copied from (see {@link #mCopyHost}), or returns null where GL will not run. It draws
     * the preview as it is, through no renderer.
     */
    @MainThread
    @Nullable private FrameEffect ensureCopyHost() {
        if (mCopyHost == null && !mGlUnavailable) {
            // Named in its failure, as it is let go after the recording.
            AtomicReference<FrameEffect> created = new AtomicReference<>();
            mCopyHost = FrameEffect.create(CameraEffect.PREVIEW, mMainExecutor, null, null,
                    null /* geometrySource */, error -> onFrameEffectFailed(created.get(), error));
            created.set(mCopyHost);
            if (mCopyHost == null) {
                mGlUnavailable = true;
            }
        }
        return mCopyHost;
    }

    /** Lets go of the effect frames are copied from, once no bind under a recording needs it. */
    @MainThread
    private void releaseCopyHost() {
        FrameEffect host = mCopyHost;
        mCopyHost = null;
        if (host != null) {
            host.release();
        }
    }

    /**
     * The format the still use case is built for: the one asked for, or JPEG while frames are
     * drawn or analysed, or a recording is bound beside it.
     *
     * <p>A drawn still is the JPEG the renderer's drawing is encoded as, and a raw or Ultra HDR
     * still cannot be drawn. So the effect wins, as it does on Camera2: the still is a drawn JPEG,
     * Ultra HDR falls back to it, and a capture asked for as RAW is refused rather than quietly
     * written as something else. A recording wins the same way, since a camera promises a RAW or
     * Ultra HDR still beside a preview alone and Camera2 takes neither while recording.</p>
     *
     * @param plain whether frames are drawn, or analysed beside the still
     * @param besideRecording whether a recording is bound beside the still
     */
    @NonNull
    static CameraView.PictureFormat boundPictureFormat(
            @NonNull CameraView.PictureFormat requested, boolean plain,
            boolean besideRecording) {
        return plain || besideRecording ? CameraView.PictureFormat.JPEG : requested;
    }

    /**
     * Brings the effect up ahead of the use cases built around it, if one is wanted and can be
     * bound. Letting one go waits for {@link #reconcileFrameEffect}, after the unbind.
     *
     * @return whether the coming bind puts frames through GL
     */
    private boolean prepareFrameEffect(boolean hasCustomStream) {
        if (!canBindFrameEffect(hasCustomStream)) {
            if (mFrameEffect != null || getDrawingRenderer() != null
                    || getDrawingTextureProvider() != null) {
                Log.w(TAG, "Camera frames bypass GL: a custom stream is attached");
            }
            return false;
        }
        retireFrameEffectForHdr();
        ensureFrameEffect();
        return mFrameEffect != null;
    }

    /**
     * Sets the effect aside for a new one where it was made for another HDR setting: whether its
     * context can draw HLG is fixed as it starts. The old one stops drawing now, since the new one
     * starts the same renderer, and is let go after the unbind.
     */
    @MainThread
    private void retireFrameEffectForHdr() {
        FrameEffect effect = mFrameEffect;
        if (effect == null || mRetiredFrameEffect != null
                || effect.isHdrInputAllowed() == effectCouldDrawHdr()) {
            return;
        }
        effect.stopDrawing();
        mRetiredFrameEffect = effect;
        mFrameEffect = null;
    }

    /**
     * Whether an effect made now could draw the camera's HLG stream: HDR is wanted, on Android 14
     * or later where EGL makes HLG windows, and the frames are drawn by one of the library's own
     * renderers, which draw HLG as well as SDR. A caller's renderer, or a camera texture of a
     * caller's, is drawn from SDR frames as it always has been. As on Camera2.
     */
    @MainThread
    private boolean effectCouldDrawHdr() {
        return Build.VERSION.SDK_INT >= 34
                && getDynamicRange() == CameraView.DynamicRange.HDR
                && getFrameRenderer() instanceof HdrFrameRenderer
                && getCameraTextureProvider() == null
                && HdrEglSurface.isSupported(HdrEglSurface.HLG);
    }

    /**
     * Whether frames drawn through the effect are HLG: HDR is wanted, the effect came up able to
     * draw HLG into an HLG output, and this camera streams HLG10. Otherwise they're SDR, the
     * preview and the recording alike, as they always were.
     */
    @MainThread
    private boolean drawsHlgThroughEffect(@NonNull CameraInfo cameraInfo) {
        FrameEffect effect = mFrameEffect;
        // A time-lapse is drawn in eight bits a channel, beside a preview that shares its input.
        // An effect made for the other HDR setting is replaced at the next bind, so what it could
        // draw decides nothing: a recording built before that bind would take its range.
        return effect != null && !drawsOwnRecording()
                && effect.isHdrInputAllowed() == effectCouldDrawHdr()
                && drawnRange(getDynamicRange() == CameraView.DynamicRange.HDR,
                        effect.drawsHlg(), streamsHlg(cameraInfo)) == DynamicRange.HLG_10_BIT;
    }

    /**
     * The range frames drawn through an effect are streamed and drawn in: HLG10 where HDR is
     * wanted, the effect draws HLG and the camera streams it; SDR otherwise. An effect draws HLG
     * only, so a camera whose HDR is PQ alone draws SDR through it.
     */
    @NonNull
    static DynamicRange drawnRange(boolean hdrWanted, boolean effectDrawsHlg,
            boolean cameraStreamsHlg) {
        return hdrWanted && effectDrawsHlg && cameraStreamsHlg
                ? DynamicRange.HLG_10_BIT : DynamicRange.SDR;
    }

    /** Whether this camera streams HLG10. */
    private static boolean streamsHlg(@NonNull CameraInfo cameraInfo) {
        return cameraInfo.querySupportedDynamicRanges(
                Collections.singleton(DynamicRange.HLG_10_BIT)).contains(DynamicRange.HLG_10_BIT);
    }

    /**
     * The range a recording is made in: through an effect, the range frames are drawn in, so a
     * recording is HDR through one of the library's renderers only where it can be drawn HLG and
     * SDR otherwise; without one, the HDR range this camera and the recorder share, as before.
     */
    @MainThread
    @NonNull
    private DynamicRange recordingRange(@NonNull CameraInfo cameraInfo) {
        if (!isDrawingFrames()) {
            return selectedDynamicRange(cameraInfo);
        }
        return drawsHlgThroughEffect(cameraInfo) ? DynamicRange.HLG_10_BIT : DynamicRange.SDR;
    }

    /**
     * The effect to bind with, letting it go when the bind does not draw frames, so that the bind
     * is the one that would have happened had nobody asked for an effect. An effect set aside for
     * another HDR setting is let go here too, after the unbind.
     */
    @Nullable private CameraEffect reconcileFrameEffect(boolean drawing) {
        FrameEffect retired = mRetiredFrameEffect;
        mRetiredFrameEffect = null;
        if (retired != null) {
            retired.release();
        }
        if (drawing) {
            return mFrameEffect;
        }
        releaseFrameEffect();
        return null;
    }

    /**
     * Tells the effect how frames are shown, which is how it turns a renderer's drawing to match.
     * Called once a camera is bound and whenever the display turns, the two things it rests on.
     */
    @MainThread
    private void updateFrameEffectOrientation() {
        updateLensGeometry();
        FrameEffect effect = mFrameEffect;
        if (effect != null) {
            effect.setShownOrientation(getRelativeCameraOrientation(), mFrontFacing);
        }
    }

    /** Reads the bound camera's calibration and zoom into what the renderer projects with. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @MainThread
    private void updateLensGeometry() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            mLensGeometry.setCalibration(null);
            return;
        }
        mLensGeometry.setCalibration(calibrationOf(camera));
        mLensGeometry.setZoomRatio(CameraInfoAnswers.zoomRatio(camera.getCameraInfo()));
    }

    /**
     * The calibration of a bound camera, or null where it cannot be read.
     *
     * <p>From the camera2 characteristics underneath, through the platform rather than through
     * Camera2CameraInfo, which hands out single keys but not the whole set - and the calibration
     * reads a dozen of them, several of which depend on each other.</p>
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private LensOptics calibrationOf(@NonNull Camera camera) {
        try {
            String cameraId = CameraInfoAnswers.camera2(camera.getCameraInfo()).getCameraId();
            CameraCharacteristics characteristics = characteristicsOf(cameraId);
            return characteristics == null ? null : LensOptics.from(characteristics);
        } catch (IllegalArgumentException | IllegalStateException | LinkageError error) {
            Log.w(TAG, "Could not read the camera's calibration", error);
            return null;
        }
    }

    private void releaseFrameEffect() {
        FrameEffect retired = mRetiredFrameEffect;
        mRetiredFrameEffect = null;
        if (retired != null) {
            retired.release();
        }
        FrameEffect effect = mFrameEffect;
        if (effect == null) return;
        mFrameEffect = null;
        effect.release();
    }

    /**
     * What CameraX reports through the effect's own error listener, from its own thread.
     *
     * <p>Reaching here means CameraX accepted the effect and then could not run it, which leaves a
     * camera that is bound but showing nothing. Letting the effect go and binding again without
     * one puts the preview back; latching stops the next bind walking into the same wall.</p>
     *
     * <p>An effect already let go is the exception. A bind made a moment before its release can
     * still hand it a surface, which it refuses because it has stopped; that says nothing about
     * GL, and latching on it would turn effects off for good after a renderer was merely swapped.
     * </p>
     *
     * @param failed the effect that failed, or null if it failed before it was returned
     */
    private void onFrameEffectFailed(@Nullable FrameEffect failed, @NonNull Throwable error) {
        runOnMainThread(() -> {
            if (mDestroyed) return;
            if (failed != null && failed != mFrameEffect && failed != mRecordingHost
                    && failed != mCopyHost) {
                Log.w(TAG, "An effect already let go refused a late surface", error);
                return;
            }
            Log.e(TAG, "Showing the camera without effects; CameraX could not run one", error);
            mGlUnavailable = true;
            releaseRecordingHost();
            releaseCopyHost();
            releaseFrameEffect();
            reconcileUseCases(false);
        });
    }

    /**
     * Names a codec and a bit rate to a recorder. AUTO and 0 leave CameraX's own.
     *
     * @param bitRate the bit rate, already held to the encoder's range, or 0
     */
    @VisibleForTesting
    static void applyVideoFormat(@NonNull Recorder.Builder builder,
            @NonNull CameraView.VideoCodec codec, int bitRate) {
        String mime = VideoFormats.mimeType(codec);
        if (mime != null) {
            builder.setVideoMimeType(mime);
        }
        if (bitRate > 0) {
            builder.setTargetVideoEncodingBitRate(bitRate);
        }
    }

    /** The codec asked for, where this device has an encoder for it, or AUTO. */
    @NonNull
    private CameraView.VideoCodec videoCodec() {
        CameraView.VideoCodec asked = getVideoCodec();
        if (!getSupportedVideoCodecs().contains(asked)) {
            Log.w(TAG, "No encoder for " + asked + "; recording with CameraX's own");
            return CameraView.VideoCodec.AUTO;
        }
        return asked;
    }

    /**
     * The steady frame rate asked for, where the camera holds that rate, or 0 for the camera's
     * own.
     */
    private int steadyFrameRate() {
        int asked = getVideoFrameRate();
        if (asked > 0 && !getSupportedVideoFrameRates().contains(asked)) {
            Log.w(TAG, "This camera doesn't hold " + asked + " frames a second; recording at its"
                    + " own");
            return 0;
        }
        return asked;
    }

    /**
     * Whether this camera could take a picture during a recording, asked before one starts: a
     * caller decides whether to offer the button then, and Camera2 answers as soon as the camera
     * opens. Asked of CameraX with the use cases a recording would bind, since that is how the
     * bind for one decides whether the still gives way.
     */
    private boolean canSnapshotWhileRecording(@NonNull CameraInfo cameraInfo,
            @NonNull Preview preview, boolean drawing,
            @NonNull Collection<Preview> streamPreviews) {
        List<UseCase> recording = new ArrayList<>();
        recording.add(preview);
        recording.add(VideoCapture.withOutput(
                newRecorderBuilder().setQualitySelector(createQualitySelector()).build()));
        recording.add(createImageCapture(cameraInfo, drawing, false /* analyzing */,
                true /* beside a recording */, false /* throughPhotoMode */));
        recording.addAll(streamPreviews);
        try {
            return cameraInfo.isSessionConfigSupported(createSessionConfig(recording));
        } catch (IllegalArgumentException | IllegalStateException error) {
            if (DEBUG) Log.d(TAG, "CameraX could not say whether it records with a still", error);
            return false;
        }
    }

    /**
     * A recorder that writes its sound as AAC where the device can. Left to itself, CameraX takes
     * the codec the camera's recording profile names, which on some devices and emulator images
     * is AMR-NB, and it drops a little AMR sound at every resume of a paused recording, so the
     * sound ends ahead of the picture. With AAC the two stay together.
     *
     * <p>AAC is asked for only where CameraX lists an encoder for it. CameraX checks the type a
     * recorder asks for against that list as it binds, and refuses to bind one that asks for a
     * type it has no encoder for: the recording, and the query whether a still can be taken
     * beside one. Elsewhere the codec stays CameraX's choice.</p>
     */
    @OptIn(markerClass = ExperimentalMimeTypeApi.class)
    @NonNull
    static Recorder.Builder newRecorderBuilder() {
        Recorder.Builder builder = new Recorder.Builder();
        try {
            if (Recorder.getSupportedAudioMimeTypes().contains(MediaFormat.MIMETYPE_AUDIO_AAC)) {
                builder.setAudioMimeType(MediaFormat.MIMETYPE_AUDIO_AAC);
            }
        } catch (RuntimeException error) {
            // The codec list would not be read, which leaves the codec to CameraX.
            Log.w(TAG, "Unable to read which sound CameraX can encode", error);
        }
        return builder;
    }

    @NonNull private SessionConfig createSessionConfig(@NonNull List<UseCase> useCases) {
        SessionConfig.Builder builder = new SessionConfig.Builder(useCases);
        int width = getWidth();
        int height = getHeight();
        if (matchesViewShape() && width > 0 && height > 0) {
            builder.setViewPort(createViewPort(width, height));
        }
        return builder.build();
    }

    @NonNull private ViewPort createViewPort(int width, int height) {
        return new ViewPort.Builder(new Rational(width, height), getTargetRotation())
                .setScaleType(ViewPort.FILL_CENTER).build();
    }

    /**
     * The range to stream the display preview in when HDR video is wanted, or null to leave it
     * unspecified, which matches whatever else is bound.
     *
     * <p>Only where it will be shown as HDR. Asking for a 10-bit preview limits what else the
     * camera can stream beside it, and on a display that cannot show HDR it buys nothing.</p>
     */
    @MainThread
    @Nullable private DynamicRange hdrPreviewRange(@NonNull CameraInfo cameraInfo) {
        if (drawsOwnRecording()) {
            // A recording of ours is drawn from the preview's stream in eight bits a channel.
            return null;
        }
        if (getFrameRenderer() != null || getCameraTextureProvider() != null) {
            return drawnPreviewRange(cameraInfo);
        }
        if (!getHdrStreams().isAvailable()) {
            return null;
        }
        if (getDynamicRange() == CameraView.DynamicRange.HDR) {
            DynamicRange range = selectedDynamicRange(cameraInfo);
            if (range.getEncoding() != DynamicRange.ENCODING_SDR) return range;
        }
        // An Ultra HDR picture is HDR too, so it is framed in HDR where the camera can.
        if (getPictureFormat() == CameraView.PictureFormat.ULTRA_HDR
                && writesUltraHdr(cameraInfo) && cameraInfo.querySupportedDynamicRanges(
                        Collections.singleton(DynamicRange.HLG_10_BIT))
                        .contains(DynamicRange.HLG_10_BIT)) {
            return DynamicRange.HLG_10_BIT;
        }
        return null;
    }

    /**
     * The range of a preview drawn through the effect: HLG10 where the effect draws HLG and the
     * HLG is worth having, on a display that shows HDR or beside an HLG recording, which shares
     * the effect's one output with the preview; otherwise left unspecified, which is SDR as
     * frames drawn through GL always were. Brings the effect up to ask it.
     */
    @MainThread
    @Nullable private DynamicRange drawnPreviewRange(@NonNull CameraInfo cameraInfo) {
        if (!canBindFrameEffect(!mSurfaceProviders.isEmpty())) {
            return null;
        }
        retireFrameEffectForHdr();
        ensureFrameEffect();
        if (!drawsHlgThroughEffect(cameraInfo)) {
            return null;
        }
        return getHdrStreams().isAvailable() || mVideoCapture != null
                ? DynamicRange.HLG_10_BIT : null;
    }

    @Override public boolean isHdrPreviewSupported() {
        Camera camera = mActiveCamera;
        if (Build.VERSION.SDK_INT < 33 || camera == null || !getHdrStreams().isAvailable()) {
            return false;
        }
        if (isDrawingFrames()) {
            return drawsHlgThroughEffect(camera.getCameraInfo());
        }
        for (DynamicRange range : camera.getCameraInfo().querySupportedDynamicRanges(
                Collections.singleton(DynamicRange.HDR_UNSPECIFIED_10_BIT))) {
            if (range.getEncoding() != DynamicRange.ENCODING_SDR) return true;
        }
        return false;
    }

    /**
     * @param hdrRange the range to stream in, the same one a recording would use, or null to
     *     leave it unspecified
     */
    @NonNull private Preview createDisplayPreview(long generation, @NonNull CameraInfo cameraInfo,
            boolean allowStabilization, @Nullable DynamicRange hdrRange) {
        Preview.Builder builder = new Preview.Builder()
                .setResolutionSelector(createResolutionSelector())
                .setTargetRotation(getTargetRotation());
        applyLens(builder, lensIdFor(cameraInfo));
        if (hdrRange != null) {
            builder.setDynamicRange(hdrRange);
        }
        boolean steadied = wantsPreviewStabilization(cameraInfo)
                || (mOwnRecordingSize != null && wantsVideoStabilization(cameraInfo));
        if (allowStabilization && !isPhotoModeOn() && steadied
                && CameraInfoAnswers.previewCapabilities(cameraInfo).isStabilizationSupported()) {
            builder.setPreviewStabilizationEnabled(true);
        }
        Range<Integer> ownRate = mOwnRecordingSize == null ? null
                : heldFrameRate(cameraInfo.getSupportedFrameRateRanges(), mOwnRecordingFrameRate);
        if (ownRate != null) {
            // Held steady, rather than slowed in the dark, as a Recorder's stream is.
            builder.setTargetFrameRate(ownRate);
        }
        applyCaptureOptions(builder, cameraInfo);
        applyPreviewResults(builder, cameraInfo, generation);
        Preview preview = builder.build();
        setDisplaySurfaceProvider(preview, generation);
        return preview;
    }

    @Override public boolean isCameraReady() {
        return mActiveCamera != null;
    }

    @Override public boolean isSnapshotWhileRecordingSupported() {
        // A slow-motion session has room for the preview and the recording and nothing else.
        return mSnapshotWhileRecording && getSlowMotionFrameRate() == 0;
    }

    @Override
    public float getHorizontalFieldOfView() {
        return fieldOfView(true /* horizontal */);
    }

    @Override
    public float getVerticalFieldOfView() {
        return fieldOfView(false /* horizontal */);
    }

    /**
     * The angle of view, read from the camera2 characteristics underneath CameraX.
     *
     * <p>CameraX does not publish the optics itself, so this goes through Camera2CameraInfo to
     * the same values the camera2 backend reads. The zoom comes from CameraX's own zoom state
     * rather than from a request, since CameraX owns the requests here.</p>
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private float fieldOfView(boolean horizontal) {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return 0f;
        }
        try {
            Camera2CameraInfo info = CameraInfoAnswers.camera2(camera.getCameraInfo());
            float[] focalLengths = info.getCameraCharacteristic(
                    CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            // The first focal length, for the reason the camera2 backend records: a zoom ratio
            // of one is the lens the camera uses by default, which is the one this array leads
            // with, and the shortest is the ultra-wide the ratio reaches by going below one.
            float focalLength = focalLengths == null || focalLengths.length == 0
                    ? 0f : focalLengths[0];
            float full = TransformMath.fieldOfViewDegrees(horizontal,
                    Build.VERSION.SDK_INT >= 23 ? info.getCameraCharacteristic(
                            CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) : null,
                    info.getCameraCharacteristic(
                            CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                    info.getCameraCharacteristic(
                            CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE),
                    info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
                    focalLength);
            if (full <= 0f) {
                return 0f;
            }

            ZoomState zoom = CameraInfoAnswers.zoomState(camera.getCameraInfo()).getValue();
            if (zoom == null) {
                return full;
            }
            return TransformMath.zoomedFieldOfViewDegrees(full, zoom.getZoomRatio());
        } catch (IllegalArgumentException | IllegalStateException | LinkageError error) {
            Log.w(TAG, "Could not work out the field of view", error);
            return 0f;
        }
    }

    @Override public boolean isFaceDetectionSupported() {
        Camera camera = mActiveCamera;
        return camera != null && faceDetectMode(camera.getCameraInfo()) != null;
    }

    @Override protected boolean setFaceDetectionEnabled(boolean enabled) {
        if (!enabled) {
            boolean wasEnabled = mFaceDetectionRequested;
            mFaceDetectionRequested = false;
            if (wasEnabled) {
                runOnMainThread(() -> reconcileUseCases(false));
            }
            return true;
        }
        if (!isFaceDetectionSupported()) {
            return false;
        }
        mFaceDetectionRequested = true;
        runOnMainThread(() -> reconcileUseCases(false));
        return true;
    }

    /**
     * Asks the camera, through Camera2, for what the preview's results carry beyond the frame:
     * the faces it is tracking, what each frame was exposed at, for the app's exposure and the
     * readings, what it says of each frame for a frame stream's lens calibrations, and how far
     * optical stabilisation moved the lens. The first capture also says the bind's camera is
     * streaming into the view.
     *
     * <p>CameraX has none of these of its own, so this goes straight to the camera2 request the
     * pipeline is going to issue anyway. That is request options and one session callback, all
     * fixed when a use case is bound, which is why turning any of them on rebinds.</p>
     *
     * @param generation the bind the preview is built for
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void applyPreviewResults(@NonNull Preview.Builder builder,
            @Nullable CameraInfo cameraInfo, long generation) {
        Integer faceMode = mFaceDetectionRequested ? faceDetectMode(cameraInfo) : null;
        // A frame stream's frames each want what the camera said of them, for their lens.
        boolean frameDetails = hasFrameStream();
        // The lens's shifts are read from the preview's results, which come with every frame, for
        // a recording and a motion stream alike: a recording's own results come only while it
        // records.
        boolean lensShifts = Build.VERSION.SDK_INT >= 28 && cameraInfo != null
                && offersOisData(cameraInfo) && (mVideoCapture != null || isMotionStreaming());
        Camera2Interop.Extender<Preview> extender = new Camera2Interop.Extender<>(builder);
        if (faceMode != null) {
            extender.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                    faceMode);
        }
        if (lensShifts) {
            extender.setCaptureRequestOption(CaptureRequest.STATISTICS_OIS_DATA_MODE,
                    CaptureRequest.STATISTICS_OIS_DATA_MODE_ON);
        }
        // One callback, since a use case takes one: the camera's first capture, the faces, what
        // each frame was exposed at, which the app's exposure is worked out from and the readings
        // report, what a frame stream's frames want of their lens, and the lens's shifts.
        boolean faces = faceMode != null;
        AtomicBoolean started = new AtomicBoolean();
        extender.setSessionCaptureCallback(new CameraCaptureSession.CaptureCallback() {
            @WorkerThread
            @Override public void onCaptureStarted(@NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request, long timestamp, long frameNumber) {
                if (started.compareAndSet(false, true)) {
                    mMainHandler.post(() -> onPreviewCaptureStarted(generation));
                }
            }

            @WorkerThread
            @Override public void onCaptureCompleted(
                    @NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request,
                    @NonNull TotalCaptureResult result) {
                if (faces) {
                    onFacesCaptured(result);
                }
                if (frameDetails) {
                    FrameCalibration.report(CameraXModule.this, result);
                }
                if (lensShifts && Build.VERSION.SDK_INT >= 28) {
                    LensShifts.report(CameraXModule.this, result);
                }
                Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                Long time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                Float focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
                Integer temperature = Build.VERSION.SDK_INT >= 36
                        ? result.get(CaptureResult.COLOR_CORRECTION_COLOR_TEMPERATURE) : null;
                mMainHandler.post(() -> onFrameResult(iso, time, focus, temperature));
            }
        });
    }

    /**
     * Notes that a bind's camera has begun capturing for its display preview, so the frames
     * reaching the view from now on are its own. A bind replaced since is ignored: its camera is
     * the one leaving.
     */
    @MainThread
    private void onPreviewCaptureStarted(long generation) {
        if (generation == mGeneration) mStreamingGeneration = generation;
    }

    /** Whether the latest bind's camera has begun capturing for the preview. */
    @Override
    @MainThread
    public boolean isPreviewStreaming() {
        return mStreamingGeneration == mGeneration;
    }

    @Override public int getMeteredIso() {
        return mMeteredIso;
    }

    @Override public long getMeteredExposureTimeNanos() {
        return mMeteredTimeNanos;
    }

    /** Whether a frame stream is attached, whose frames are analyzed. */
    private boolean hasFrameStream() {
        for (VideoRecorder.SurfaceProvider provider : mSurfaceProviders) {
            if (provider instanceof FrameStream.FrameSurfaceProvider) {
                return true;
            }
        }
        return false;
    }

    /** Whether a camera can say, with each frame, how far its optical stabilisation moved. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @RequiresApi(28)
    private static boolean offersOisData(@NonNull CameraInfo cameraInfo) {
        int[] modes = CameraInfoAnswers.camera2(cameraInfo).getCameraCharacteristic(
                CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES);
        if (modes != null) {
            for (int mode : modes) {
                if (mode == CameraCharacteristics.STATISTICS_OIS_DATA_MODE_ON) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * A camera that reports its lens's shifts is asked for them, on the preview, only while a
     * motion stream runs or a recording is bound, which is a request option fixed at binding.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Override
    protected void onMotionStreamChanged() {
        Camera camera = mActiveCamera;
        if (Build.VERSION.SDK_INT >= 28 && camera != null
                && offersOisData(camera.getCameraInfo())) {
            runOnMainThread(() -> reconcileUseCases(false));
        }
    }

    /** The camera a lens was read from, which {@link #mCalibrationLens} is for, or null. */
    @Nullable
    private volatile CameraInfo mCalibrationCamera;

    /** What {@link #mCalibrationCamera} says of its lens, or null. */
    @Nullable
    private volatile FrameCalibration.Lens mCalibrationLens;

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @Nullable
    @Override
    protected FrameCalibration.Lens getCalibrationLens() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return null;
        }
        CameraInfo info = camera.getCameraInfo();
        if (info != mCalibrationCamera) {
            mCalibrationLens = FrameCalibration.lens(
                    CameraInfoAnswers.camera2(info)::getCameraCharacteristic);
            mCalibrationCamera = info;
        }
        return mCalibrationLens;
    }

    /**
     * Reads a frame's result, on the main thread: what the camera's own metering chose, while it
     * chooses, for working out an exposure with one half fixed, and the readings for the view.
     */
    @MainThread
    private void onFrameResult(@Nullable Integer iso, @Nullable Long time, @Nullable Float focus,
            @Nullable Integer temperature) {
        if (!isExposureManual() && iso != null && time != null) {
            mMeteredIso = iso;
            mMeteredTimeNanos = time;
        }
        if (wantsReadings()) {
            onCaptureReadings(iso == null ? 0 : iso, time == null ? 0 : time,
                    focus == null ? Float.NaN : focus, temperature == null ? 0 : temperature);
        }
    }

    /** The richest face detection mode the bound camera supports, or null if it has none. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private Integer faceDetectMode(@Nullable CameraInfo cameraInfo) {
        if (cameraInfo == null) {
            return null;
        }
        try {
            Camera2CameraInfo camera2 = CameraInfoAnswers.camera2(cameraInfo);
            int[] modes = camera2.getCameraCharacteristic(
                    CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES);
            Integer maxFaces = camera2.getCameraCharacteristic(
                    CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT);
            if (modes == null || maxFaces == null || maxFaces <= 0) {
                return null;
            }
            boolean simple = false;
            for (int mode : modes) {
                if (mode == CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_FULL) {
                    return CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_FULL;
                }
                if (mode == CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_SIMPLE) {
                    simple = true;
                }
            }
            return simple ? CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_SIMPLE : null;
        } catch (RuntimeException | LinkageError error) {
            // A camera CameraX is not driving through camera2 cannot answer this at all.
            if (DEBUG) Log.d(TAG, "Camera cannot report its face detection modes", error);
            return null;
        }
    }

    /** Translates a capture result's faces and hands them to the view, on the main thread. */
    private void onFacesCaptured(@NonNull TotalCaptureResult result) {
        android.hardware.camera2.params.Face[] detected =
                result.get(CaptureResult.STATISTICS_FACES);
        if (detected == null) {
            detected = new android.hardware.camera2.params.Face[0];
        }
        if (detected.length == 0 && mLastFaceCount == 0) {
            return;
        }
        mLastFaceCount = detected.length;

        List<Face> faces = new ArrayList<>(detected.length);
        for (android.hardware.camera2.params.Face face : detected) {
            Rect bounds = face.getBounds();
            if (bounds == null) {
                continue;
            }
            faces.add(Face.create(bounds, face.getScore(), face.getId(),
                    face.getLeftEyePosition(), face.getRightEyePosition(),
                    face.getMouthPosition()));
        }
        onFacesDetected(faces, faceToViewTransform(result));
    }

    /**
     * Maps face bounds onto the view.
     *
     * <p>Faces are reported in active-array coordinates, so the region being previewed is the crop
     * region the request ended up with. The rotation is the one CameraX publishes for the stream:
     * its transformation info already states the turn from the sensor to the target rotation,
     * which is exactly what sensor coordinates need to become view coordinates.</p>
     */
    @NonNull
    private Matrix faceToViewTransform(@NonNull TotalCaptureResult result) {
        Rect region = result.get(CaptureResult.SCALER_CROP_REGION);
        if (region == null) {
            region = activeArraySize();
        }
        SurfaceRequest.TransformationInfo information = mTransformationInfo;
        if (region == null || information == null) {
            return new Matrix();
        }
        return TransformMath.centerCrop(new RectF(region),
                CameraXMath.within360(information.getRotationDegrees()),
                false /* mirroring is the caller's decision */,
                getView().getWidth(), getView().getHeight());
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private Rect activeArraySize() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return null;
        }
        CameraInfo cameraInfo = camera.getCameraInfo();
        try {
            return CameraInfoAnswers.camera2(cameraInfo).getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        } catch (RuntimeException | LinkageError error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its active array", error);
            return null;
        }
    }

    /** Whether a stream carries 10-bit HLG or PQ, which shows as HDR where the display can. */
    private static boolean isTenBitHdr(@NonNull DynamicRange range) {
        int encoding = range.getEncoding();
        return range.getBitDepth() == DynamicRange.BIT_DEPTH_10_BIT
                && encoding != DynamicRange.ENCODING_SDR
                && encoding != DynamicRange.ENCODING_UNSPECIFIED
                && encoding != DynamicRange.ENCODING_HDR_UNSPECIFIED;
    }

    /**
     * Answers the display preview's requests for a surface on the main thread, each told when
     * CameraX made it.
     */
    @MainThread
    private void setDisplaySurfaceProvider(@NonNull Preview preview, long generation) {
        // Taken on the thread CameraX asks from, and handed to the main thread with the time, so
        // a main thread held up past the request shows in how long the request waited.
        preview.setSurfaceProvider(Runnable::run, request -> {
            long requestedAt = SystemClock.uptimeMillis();
            mMainExecutor.execute(() -> provideDisplaySurface(generation, request, requestedAt));
        });
    }

    /**
     * @param requestedAt when CameraX asked for the surface, in {@link SystemClock#uptimeMillis}
     */
    @MainThread
    private void provideDisplaySurface(long generation, @NonNull SurfaceRequest request,
            long requestedAt) {
        SurfaceTexture texture = getSurfaceTexture();
        if (texture == null || generation != mGeneration || !mOpenRequested) {
            request.willNotProvideSurface();
            return;
        }
        long waited = SystemClock.uptimeMillis() - requestedAt;
        // A host that has gone binds afresh as it comes back.
        if (waited > LATE_DISPLAY_SURFACE_MILLIS && !mReboundForLateSurface && isHostActive()) {
            // CameraX sets a camera's surfaces up once, and gives up on one it isn't handed in
            // time without saying so: the camera stays bound with nothing on screen. A new bind
            // asks again, of a main thread that is free now.
            mReboundForLateSurface = true;
            Log.w(TAG, "The preview's surface reached CameraX " + waited
                    + " ms after it asked, too late for it, so the camera binds again");
            request.willNotProvideSurface();
            mMainHandler.post(() -> {
                if (generation == mGeneration && !isRecordingUnderWay()) reconcileUseCases(true);
            });
            return;
        }
        // An HDR stream holds the window in HDR colour mode until the camera is done with it.
        HdrStreams.Hold hdrHold = isTenBitHdr(request.getDynamicRange())
                ? getHdrStreams().hold() : null;
        Size resolution = request.getResolution();
        // CameraX reads the texture's size when it configures the session, after this returns,
        // so the size is kept through any resize until then and for as long as the stream lasts.
        setPreviewBufferSize(request, texture, resolution.getWidth(), resolution.getHeight());
        request.setTransformationInfoListener(mMainExecutor, information -> {
            if (generation != mGeneration) return;
            mPreviewResolution = resolution;
            mTransformationInfo = information;
            applyPreviewTransform();
        });
        Surface surface = new Surface(texture);
        // Counted before it is given, so a result that comes straight back still has its match.
        mDisplaySurfaceReleases.provided(surface);
        request.provideSurface(surface, mMainExecutor, result -> {
            request.clearTransformationInfoListener();
            surface.release();
            clearPreviewBufferSize(request);
            if (hdrHold != null) hdrHold.release();
            if (DEBUG) Log.d(TAG, "Display surface released with result " + result.getResultCode());
            // Last, as what waited may release the texture.
            mDisplaySurfaceReleases.released(surface);
        });
    }

    /**
     * @param drawing whether the bind puts frames through GL, which makes every still a JPEG
     * @param analyzing whether analysis is bound beside the still. A camera promises a RAW or
     *     Ultra HDR still beside a preview alone, so the still is then a JPEG taken as it is asked
     *     for, as it is beside a Camera2 stream, at the size it would be apart from the analysis.
     * @param besideRecording whether the still is bound beside a recording, which makes it a JPEG
     *     too: Camera2 takes neither a RAW nor an Ultra HDR still while recording
     * @param throughPhotoMode whether the bind runs the camera's own photo mode, whose session
     *     keeps no frames and writes a JPEG
     */
    @OptIn(markerClass = ExperimentalZeroShutterLag.class)
    @NonNull private ImageCapture createImageCapture(@NonNull CameraInfo cameraInfo,
            boolean drawing, boolean analyzing, boolean besideRecording,
            boolean throughPhotoMode) {
        if (mBesideOthers) {
            return createConcurrentImageCapture();
        }
        // A photo mode writes a JPEG, but for the camera's own HDR where it writes Ultra HDR.
        boolean photoModeJpeg = isPhotoModeOn() && !ownPhotoModeWritesUltraHdr();
        CameraView.PictureFormat format = boundPictureFormat(getPictureFormat(),
                drawing || analyzing || photoModeJpeg, besideRecording);
        int captureMode = getCaptureMode(cameraInfo, format, analyzing, throughPhotoMode);
        boolean keepsFrames = captureMode == ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG;
        ImageCapture.Builder builder = new ImageCapture.Builder()
                .setResolutionSelector(createImageResolutionSelector(analyzing && !keepsFrames
                        ? sizesBesideAnalysis(cameraInfo, format) : Collections.emptyList()))
                .setTargetRotation(getTargetRotation())
                .setFlashMode(getFlashMode())
                .setCaptureMode(captureMode)
                .setJpegQuality(stillJpegQuality());
        applyLens(builder, lensIdFor(cameraInfo));
        applyCaptureOptions(builder, cameraInfo);
        // Checked against this camera as well as on request, since the lens may have changed.
        if (format == CameraView.PictureFormat.ULTRA_HDR && writesUltraHdr(cameraInfo)) {
            builder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR);
        }
        Size sensorSize = DngWriter.sensorSize(cameraCharacteristics(cameraInfo));
        if (writesRaw(format) && writesRaw(cameraInfo, format) && sensorSize != null) {
            builder.setOutputFormat(outputFormatFor(format));
            // DngCreator only writes a frame the sensor's size, so that is the one size asked for.
            // Should CameraX not offer it after all, its own choice stands and a frame of the
            // wrong size fails the capture rather than the bind.
            builder.setResolutionSelector(new ResolutionSelector.Builder()
                    .setResolutionFilter((sizes, rotation) -> sizes.contains(sensorSize)
                            ? Collections.singletonList(sensorSize) : sizes)
                    .build());
            applyStillCaptureCallback(builder, true);
        } else {
            applyStillCaptureCallback(builder, false);
        }
        return builder.build();
    }

    /**
     * Tells the module when the camera captures each frame while recording, so the camera's
     * motion is timed from the first frame the recorder takes.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void applyFrameTimes(@NonNull VideoCapture.Builder<Recorder> builder) {
        new Camera2Interop.Extender<>(builder).setSessionCaptureCallback(
                new CameraCaptureSession.CaptureCallback() {
                    @WorkerThread
                    @Override public void onCaptureStarted(
                            @NonNull CameraCaptureSession session,
                            @NonNull CaptureRequest request, long timestamp, long frameNumber) {
                        onCameraFrame(timestamp);
                    }

                    @WorkerThread
                    @Override public void onCaptureCompleted(
                            @NonNull CameraCaptureSession session,
                            @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
                        Long skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
                        if (skew != null) {
                            onFrameReadout(skew);
                        }
                    }
                });
    }

    /**
     * Asks for how far optical stabilisation moves the picture, with each frame of a recording,
     * where the camera can say: the recording keeps it beside the gyroscope.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void applyOisData(@NonNull VideoCapture.Builder<Recorder> builder,
            @NonNull CameraInfo cameraInfo) {
        if (Build.VERSION.SDK_INT >= 28 && offersOisData(cameraInfo)) {
            new Camera2Interop.Extender<>(builder).setCaptureRequestOption(
                    CaptureRequest.STATISTICS_OIS_DATA_MODE,
                    CaptureRequest.STATISTICS_OIS_DATA_MODE_ON);
        }
    }

    /**
     * The still a camera streaming beside another takes: a JPEG no larger than s1440p, the most
     * the concurrent stream combinations promise beside a preview, taken without kept frames,
     * which would need a stream of their own.
     */
    @NonNull private ImageCapture createConcurrentImageCapture() {
        ImageCapture.Builder builder = new ImageCapture.Builder();
        applyLens(builder, mBindingLensId);
        return builder
                .setResolutionSelector(new ResolutionSelector.Builder()
                        .setAspectRatioStrategy(getOutputAspectRatioStrategy())
                        .setResolutionStrategy(new ResolutionStrategy(CONCURRENT_STILL_SIZE,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                        .build())
                .setTargetRotation(getTargetRotation())
                .setFlashMode(getFlashMode())
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setJpegQuality(stillJpegQuality())
                .build();
    }

    /**
     * Hears each still's capture result: how a burst picture was exposed, and, for a RAW still,
     * the metadata its DNG is written with.
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void applyStillCaptureCallback(@NonNull ImageCapture.Builder builder, boolean raw) {
        new Camera2Interop.Extender<>(builder).setSessionCaptureCallback(
                new StillCaptureCallback(raw));
    }

    /** Whether a format writes a DNG, with or without a JPEG beside it. */
    private static boolean writesRaw(@NonNull CameraView.PictureFormat format) {
        return format == CameraView.PictureFormat.RAW
                || format == CameraView.PictureFormat.RAW_JPEG;
    }

    /** Whether a bound use case was configured to capture RAW. */
    private static boolean writesRaw(@NonNull ImageCapture imageCapture) {
        int format = imageCapture.getOutputFormat();
        return format == ImageCapture.OUTPUT_FORMAT_RAW
                || format == ImageCapture.OUTPUT_FORMAT_RAW_JPEG;
    }

    /**
     * Whether this camera can be asked for a DNG in a given format: CameraX has to offer the
     * output format, and the camera a RAW output at a size DngCreator accepts.
     */
    private boolean writesRaw(
            @NonNull CameraInfo cameraInfo, @NonNull CameraView.PictureFormat format) {
        try {
            return ImageCapture.getImageCaptureCapabilities(cameraInfo).getSupportedOutputFormats()
                    .contains(outputFormatFor(format))
                    && DngWriter.sensorSize(cameraCharacteristics(cameraInfo)) != null;
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not ask whether this camera writes RAW", error);
            return false;
        }
    }

    private static int outputFormatFor(@NonNull CameraView.PictureFormat format) {
        switch (format) {
            case RAW:
                return ImageCapture.OUTPUT_FORMAT_RAW;
            case RAW_JPEG:
                return ImageCapture.OUTPUT_FORMAT_RAW_JPEG;
            case ULTRA_HDR:
                return ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR;
            case JPEG:
                // Fall-through
            default:
                return ImageCapture.OUTPUT_FORMAT_JPEG;
        }
    }

    @Nullable private CameraCharacteristics cameraCharacteristics(@Nullable Camera camera) {
        return camera == null ? null : cameraCharacteristics(camera.getCameraInfo());
    }

    /**
     * A camera's characteristics, whole, through the camera2 camera underneath CameraX.
     *
     * <p>DngCreator reads them whole rather than a key at a time, which Camera2CameraInfo is
     * limited to, so they come from CameraManager by the id it reports.</p>
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable private CameraCharacteristics cameraCharacteristics(@NonNull CameraInfo cameraInfo) {
        String cameraId;
        try {
            cameraId = CameraInfoAnswers.camera2(cameraInfo).getCameraId();
        } catch (RuntimeException | LinkageError error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its id", error);
            return null;
        }
        return characteristicsOf(cameraId);
    }

    /**
     * A camera's characteristics, from the cache. On the main thread, only those already
     * fetched: one that isn't yet, such as a camera plugged in since, is fetched off it, and the
     * snapshot published again once it's in.
     *
     * @return null where they haven't been fetched, or the camera can't report them
     */
    @AnyThread
    @Nullable
    private CameraCharacteristics characteristicsOf(@NonNull String cameraId) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return mCharacteristics.get(cameraId);
        }
        CameraCharacteristics characteristics = mCharacteristics.peek(cameraId);
        if (characteristics == null && mCharacteristicsRequested.add(cameraId)) {
            CHARACTERISTICS_EXECUTOR.execute(() -> {
                boolean fetched = mCharacteristics.get(cameraId) != null;
                mMainExecutor.execute(() -> {
                    mCharacteristicsRequested.remove(cameraId);
                    if (fetched) publishSnapshot();
                });
            });
        }
        return characteristics;
    }

    private static boolean writesUltraHdr(@NonNull CameraInfo cameraInfo) {
        try {
            return ImageCapture.getImageCaptureCapabilities(cameraInfo).getSupportedOutputFormats()
                    .contains(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR);
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not ask which picture formats this camera writes", error);
            return false;
        }
    }

    @AnyThread
    @Override protected boolean writesPictureFormat(CameraView.PictureFormat format) {
        Camera camera = mActiveCamera;
        if (writesRaw(format)) {
            // A drawn picture is a JPEG, so there is no sensor frame to write a DNG from.
            return camera != null && !isDrawingFrames()
                    && writesRaw(camera.getCameraInfo(), format);
        }
        if (format != CameraView.PictureFormat.ULTRA_HDR) {
            return super.writesPictureFormat(format);
        }
        // In the colour space asked for, as on the camera2 backend: the gain map is the camera's
        // own, so one that lists no Display P3 for JPEG_R cannot write a wide-gamut Ultra HDR.
        return camera != null && !isDrawingFrames() && writesUltraHdr(camera.getCameraInfo())
                && (getColorSpace() == CameraView.ColorSpace.SRGB || listsColorSpace(
                        camera.getCameraInfo(), getColorSpace(), ImageFormat.JPEG_R));
    }

    @Override protected boolean isDrawingFrames() {
        return mFrameEffect != null;
    }

    @Override public void setPictureFormat(CameraView.PictureFormat format) {
        CameraView.PictureFormat before = getPictureFormat();
        super.setPictureFormat(format);
        if (getPictureFormat() != before) {
            // The format belongs to the use case, not to a capture. So does the JPEG's quality,
            // which is the highest for a picture that is to be encoded as HEIF.
            rebindConfiguration();
        }
    }

    @NonNull private ImageAnalysis createImageAnalysis() {
        ExecutorService executor = mAnalysisExecutor;
        CameraXFrameAnalyzer analyzer = mFrameAnalyzer;
        if (executor == null || analyzer == null) {
            throw new IllegalStateException("Barcode analysis requested without an analyzer executor");
        }
        Size maxSize = analyzer.getMaxSize();
        ImageAnalysis.Builder analysisBuilder = new ImageAnalysis.Builder();
        applyLens(analysisBuilder, mBindingLensId);
        ImageAnalysis analysis = analysisBuilder
                .setResolutionSelector(maxSize == null
                        ? createResolutionSelector()
                        : createStreamResolutionSelector(maxSize))
                .setTargetRotation(getTargetRotation())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build();
        analysis.setAnalyzer(executor, analyzer);
        return analysis;
    }

    /**
     * An analysis feeding a frame stream, at the size a Preview for the stream would be given,
     * with its frames labelled as that Preview's would be.
     */
    @NonNull private StreamAnalysis createStreamAnalysis(
            @NonNull FrameStream.FrameSurfaceProvider stream, @NonNull CameraInfo cameraInfo) {
        Size maxSize = stream.getMaxSize();
        return StreamAnalysis.create(stream,
                maxSize == null ? createResolutionSelector()
                        : createStreamResolutionSelector(maxSize),
                getTargetRotation(), cameraInfo.getSensorRotationDegrees(), mFrontFacing,
                mStreamAnalysisExecutor);
    }

    /**
     * The attached streams a bind gives outputs to: all of them, but those attached during the
     * recording, which get none under it (see {@link #mStreamsAttachedDuringRecording}).
     */
    @MainThread
    @NonNull private Collection<VideoRecorder.SurfaceProvider> streamsToBind() {
        if (mStreamsAttachedDuringRecording.isEmpty()) return mSurfaceProviders;
        List<VideoRecorder.SurfaceProvider> streams = new ArrayList<>(mSurfaceProviders);
        streams.removeAll(mStreamsAttachedDuringRecording);
        return streams;
    }

    /** One thread, started when frames come and ended once they stop for a second. */
    @NonNull private static Executor newStreamAnalysisExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "CameraView-StreamAnalysis");
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * The frame stream that takes the analysis slot when the module's own analysis leaves it free:
     * the first attached whose frames are YUV, which is what an analysis reads. Any other stream
     * is bound as a Preview, as before.
     *
     * <p>There is one slot, because a camera holds a preview, a still and one analysis, and a
     * second analysis is a fourth output few cameras hold. The module's own analysis (the barcode
     * scanner or the segmenter) keeps the slot whenever it is bound, since it has no other way to
     * read frames, and a frame stream then takes a Preview, which a recording pauses. Two frame
     * streams do not share the slot either: one size cannot keep both caps, nor follow the
     * preview for one while capping the other.</p>
     */
    @VisibleForTesting
    @Nullable
    static FrameStream.FrameSurfaceProvider streamToAnalyze(
            @NonNull Collection<VideoRecorder.SurfaceProvider> surfaceProviders) {
        for (VideoRecorder.SurfaceProvider surfaceProvider : surfaceProviders) {
            if (surfaceProvider instanceof FrameStream.FrameSurfaceProvider) {
                FrameStream.FrameSurfaceProvider frames =
                        (FrameStream.FrameSurfaceProvider) surfaceProvider;
                if (frames.getImageFormat() == ImageFormat.YUV_420_888) {
                    return frames;
                }
            }
        }
        return null;
    }

    /**
     * Adds frame analysis to a recording's use cases where the camera holds it beside them, and
     * leaves them as they were otherwise.
     *
     * @return whether the analysis joined
     */
    @VisibleForTesting
    static boolean joinsRecording(@NonNull List<UseCase> useCases, @NonNull UseCase analysis,
            @NonNull Combinations camera) {
        useCases.add(analysis);
        if (camera.holds(useCases)) {
            return true;
        }
        useCases.remove(analysis);
        return false;
    }

    /** What a camera can bind at once. */
    @VisibleForTesting
    interface Combinations {
        /** Whether the camera holds these use cases together. */
        boolean holds(@NonNull List<UseCase> useCases);
    }

    /** Asks a camera about each set of use cases once, and answers again from what it said. */
    @VisibleForTesting
    static final class AskedOnce implements Combinations {
        /** The camera asked. */
        @NonNull private final Combinations mCamera;
        /** What it said of each set asked about. */
        @NonNull private final Map<Set<UseCase>, Boolean> mAnswers = new HashMap<>();

        AskedOnce(@NonNull Combinations camera) {
            mCamera = camera;
        }

        @Override
        public boolean holds(@NonNull List<UseCase> useCases) {
            Set<UseCase> set = new HashSet<>(useCases);
            Boolean answer = mAnswers.get(set);
            if (answer == null) {
                answer = mCamera.holds(useCases);
                mAnswers.put(set, answer);
            }
            return answer;
        }
    }

    /** What a recording's bind keeps beside the preview and the recording. */
    @VisibleForTesting
    static final class RecordingFit {
        /** Whether the still is kept. */
        final boolean still;
        /** Whether frame analysis joins the recording. */
        final boolean streamAnalysis;
        /** Whether the module's own analysis is kept. */
        final boolean imageAnalysis;

        RecordingFit(boolean still, boolean streamAnalysis, boolean imageAnalysis) {
            this.still = still;
            this.streamAnalysis = streamAnalysis;
            this.imageAnalysis = imageAnalysis;
        }
    }

    /**
     * Fits the outputs a recording binds beside it to what the camera holds, taking out of
     * {@code useCases} any it doesn't.
     *
     * <p>Not every camera holds a preview, a recording and a still at once, and asked for more
     * than it holds, the bind fails and the recording with it, so the still gives way. Frame
     * analysis joins only where the camera holds it beside everything the recording has without
     * it, so it never costs the recording its still; where it doesn't fit, frames pause until the
     * recording ends. The module's own analysis gives way last, as recordings were before it
     * could stay. Everything at once is asked about first, so that a camera holding it all, as
     * most do, is asked once.</p>
     *
     * @param useCases what the recording binds, the recording and the still among them
     * @param still the still, or null for none
     * @param streamAnalysis frame analysis's use case, not yet in {@code useCases}, or null
     * @param imageAnalysis the module's own analysis, in {@code useCases}, or null
     */
    @VisibleForTesting
    @NonNull
    static RecordingFit fitBesideRecording(@NonNull List<UseCase> useCases,
            @Nullable UseCase still, @Nullable UseCase streamAnalysis,
            @Nullable UseCase imageAnalysis, @NonNull Combinations camera) {
        boolean joined = streamAnalysis != null
                && joinsRecording(useCases, streamAnalysis, camera);
        boolean keepsStill = still != null;
        if (keepsStill && !camera.holds(useCases)) {
            useCases.remove(still);
            keepsStill = false;
        }
        if (streamAnalysis != null && !joined) {
            joined = joinsRecording(useCases, streamAnalysis, camera);
        }
        boolean keepsAnalysis = imageAnalysis != null;
        if (keepsAnalysis && !camera.holds(useCases)) {
            useCases.remove(imageAnalysis);
            keepsAnalysis = false;
        }
        return new RecordingFit(keepsStill, joined, keepsAnalysis);
    }

    /**
     * @param sdr whether to ask for SDR outright. Left unspecified, a stream matches the 10-bit
     *     range of an HDR display preview, and the encoder behind a stream is 8-bit.
     * @param analyzed the stream an analysis feeds instead, if one does
     */
    @NonNull private Map<VideoRecorder.SurfaceProvider, Preview> createStreamPreviews(
            long generation, boolean sdr, @Nullable VideoRecorder.SurfaceProvider analyzed) {
        Map<VideoRecorder.SurfaceProvider, Preview> previews = new LinkedHashMap<>();
        for (VideoRecorder.SurfaceProvider surfaceProvider : streamsToBind()) {
            if (surfaceProvider == analyzed
                    || !shouldBindStream(surfaceProvider, mVideoCapture != null)) {
                continue;
            }
            Size maxSize = surfaceProvider.getMaxSize();
            Preview.Builder builder = new Preview.Builder()
                    .setResolutionSelector(maxSize == null
                            ? createResolutionSelector()
                            : createStreamResolutionSelector(maxSize))
                    .setTargetRotation(getTargetRotation());
            applyLens(builder, mBindingLensId);
            if (sdr) {
                builder.setDynamicRange(DynamicRange.SDR);
            }
            Preview preview = builder.build();
            preview.setSurfaceProvider(mMainExecutor, request -> {
                if (generation != mGeneration || !mOpenRequested) {
                    request.willNotProvideSurface();
                    return;
                }
                try {
                    Size resolution = request.getResolution();
                    Surface surface = surfaceProvider.getSurface(
                            resolution.getWidth(), resolution.getHeight(), getSensorOrientation(), mFrontFacing);
                    mStreamSurfaceReleases.provided(surfaceProvider);
                    request.provideSurface(surface, mMainExecutor, result -> {
                        if (DEBUG) Log.d(TAG, "Stream surface released with result " + result.getResultCode());
                        mStreamSurfaceReleases.released(surfaceProvider);
                    });
                } catch (RuntimeException error) {
                    Log.e(TAG, "Unable to provide CameraX stream surface", error);
                    request.willNotProvideSurface();
                }
            });
            previews.put(surfaceProvider, preview);
        }
        return previews;
    }

    /**
     * Whether a stream is bound as a Preview now: frame analysis that is not fed by the analysis
     * slot gives way to a recording, and joins the bind made once it ends.
     *
     * <p>A recording beside a stream is more outputs than most cameras hold, and CameraX then
     * shares one stream among them, copying it to each with OpenGL. That suits an encoder's
     * surface, but not a reader of YUV planes, which is handed buffers it cannot lock.</p>
     */
    @VisibleForTesting
    static boolean shouldBindStream(
            @NonNull VideoRecorder.SurfaceProvider surfaceProvider, boolean recording) {
        return !recording || !(surfaceProvider instanceof FrameStream.FrameSurfaceProvider);
    }

    /**
     * A preview that feeds the motion photo encoder through a renderer of its own, or null when
     * pictures carry no clip now.
     *
     * <p>The renderer draws the part of each frame the still shows, which a view port crops to
     * the view's shape, and mirrors a front camera's frames as its still is mirrored. The frames
     * are otherwise drawn as the camera wrote them and the clip tagged with how to turn them, as
     * the still is.</p>
     */
    @MainThread
    @Nullable private Preview createMotionPreview(long generation) {
        MotionPhotoRecorder recorder = getMotionPhotoRecorder();
        if (recorder == null) return null;
        Preview.Builder builder = new Preview.Builder()
                .setResolutionSelector(createStreamResolutionSelector(recorder.getMaxSize()))
                .setTargetRotation(getTargetRotation());
        applyLens(builder, mBindingLensId);
        Preview preview = builder.build();
        preview.setSurfaceProvider(mMainExecutor, request -> {
            if (generation != mGeneration || !mOpenRequested) {
                request.willNotProvideSurface();
                return;
            }
            RenderedMotionInput input;
            try {
                // The view port's crop comes with the transformation info, straight after.
                input = RenderedMotionInput.start(recorder, request.getResolution(),
                        GlMath.quarterTurn(getRelativeCameraOrientation()), mFrontFacing,
                        true /* cropToFollow */);
            } catch (IllegalStateException error) {
                Log.w(TAG, "Unable to start the motion photo encoder", error);
                input = null;
            }
            if (input == null) {
                request.willNotProvideSurface();
                return;
            }
            RenderedMotionInput started = input;
            request.setTransformationInfoListener(mMainExecutor, info -> {
                try {
                    started.setCrop(info.getCropRect());
                } catch (IllegalStateException error) {
                    Log.w(TAG, "Unable to crop the motion photo clip", error);
                }
            });
            request.provideSurface(started.getSurface(), mMainExecutor,
                    result -> started.release());
        });
        return preview;
    }

    /**
     * Whether this camera can take motion photos: an encoder to feed, GL to draw the clip with, and
     * a lens that has not turned down the extra stream.
     */
    @Override public boolean isMotionPhotoSupported() {
        return !mGlUnavailable && !mMotionPhotoRefusals.contains(mFrontFacing)
                && MotionPhotoRecorder.isSupported();
    }

    @Override protected void onMotionPhotoChanged() {
        runOnMainThread(() -> {
            if (mOpenRequested && !isRecordingUnderWay() && !mPaused && isHostActive()) {
                reconcileUseCases(false);
            }
        });
    }

    private void unbindCurrentUseCases() {
        SessionConfig session = mBoundSessionConfig;
        mBoundSessionConfig = null;
        if (mCameraProvider != null && session != null) {
            // A session is unbound as a whole: its use cases cannot be unbound one by one.
            try {
                mCameraProvider.unbind(session);
            } catch (RuntimeException error) {
                Log.w(TAG, "Unable to unbind the CameraX session", error);
            }
        } else if (mCameraProvider != null && !mBoundUseCases.isEmpty()
                && !ConcurrentBinding.isMember(mMember)) {
            // Bound beside another view, nothing less than everything can be unbound, which the
            // next bind or letting the camera go does.
            try {
                mCameraProvider.unbind(mBoundUseCases.toArray(new UseCase[0]));
            } catch (RuntimeException error) {
                Log.w(TAG, "Unable to unbind CameraX use cases", error);
            }
        }
        mBoundSessionConfig = null;
        mBoundUseCases.clear();
        mBoundStreamPreviews.clear();
        mRawPairer.clear();
        if (mObservedCameraState != null && mCameraStateObserver != null) {
            mObservedCameraState.removeObserver(mCameraStateObserver);
        }
        mObservedCameraState = null;
        mCameraStateObserver = null;
        cancelRecoveryDeadline();
        cancelBusyDeadline();
        // Nothing more is heard of the camera's open, so nothing waits on it any longer.
        settleCamera();
        mActiveCamera = null;
        mPreview = null;
        mImageCapture = null;
        mImageAnalysis = null;
        StreamAnalysis streamAnalysis = mStreamAnalysis;
        mStreamAnalysis = null;
        if (streamAnalysis != null) streamAnalysis.stop();
        mPreviewResolution = null;
        mTransformationInfo = null;
        publishSnapshot();
    }

    private void releaseAllUseCases() {
        unbindCurrentUseCases();
        letCameraGo();
        mVideoCapture = null;
        mSlowMotion = null;
        mVideoRecording = null;
        OwnRecording own = mOwnRecording;
        mOwnRecording = null;
        if (own != null) {
            // Finished all the same, though nobody is left to be told.
            own.stop();
        }
        mVideoFile = null;
        endStreamsAttachedDuringRecording();
        releaseBarcodeAnalysisResources();
        // After unbinding, because the renderer is drawing into surfaces those use cases own. The
        // GL context does not survive the camera being let go: a renderer kept running against no
        // camera holds a thread and a context for as long as the view exists.
        mTimeLapse = null;
        mOwnRecordingSize = null;
        mOwnRecordingFrameRate = 0;
        releaseRecordingStreams();
        releaseRecordingHost();
        releaseCopyHost();
        mFramesSource = null;
        releaseFrameEffect();
        mShownPreviewResolution = null;
        mShownTransformationInfo = null;
        setTransform(new Matrix());
    }

    @NonNull private ResolutionSelector createResolutionSelector() {
        ResolutionSelector.Builder builder = new ResolutionSelector.Builder().setAspectRatioStrategy(getAspectRatioStrategy());
        Size recording = mOwnRecordingSize;
        if (recording != null) {
            // A recording of ours is drawn from the preview's frames, at its own size.
            return builder.setResolutionStrategy(new ResolutionStrategy(recording,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build();
        }
        int width = getWidth();
        int height = getHeight();
        if (width > 0 && height > 0) {
            builder.setResolutionStrategy(new ResolutionStrategy(
                    new Size(width, height), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER));
        }
        return builder.build();
    }

    /**
     * Resolution for a custom stream whose caller has capped it, because it is leaving the device
     * over a link the preview resolution would not fit through. Prefers the largest supported
     * size at or below the cap, and only exceeds it when the camera offers nothing smaller.
     */
    @NonNull private ResolutionSelector createStreamResolutionSelector(@NonNull Size maxSize) {
        return new ResolutionSelector.Builder()
                .setAspectRatioStrategy(getAspectRatioStrategy())
                .setResolutionStrategy(new ResolutionStrategy(
                        maxSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build();
    }

    /** @param heldTo the only sizes the still may take, or none to leave it to its quality */
    @NonNull private ResolutionSelector createImageResolutionSelector(@NonNull List<Size> heldTo) {
        return imageResolutionSelector(getQuality(), getOutputAspectRatioStrategy(), heldTo,
                recorderAspectRatio() != AspectRatio.RATIO_DEFAULT);
    }

    /**
     * The sizes a still beside analysis that keeps no frames is held to: those CameraX holds a
     * still to when it takes it from kept frames, where that is how it would be taken apart from
     * the analysis.
     *
     * <p>CameraX holds a zero-shutter-lag still to the sizes the camera reprocesses a kept frame
     * at, whatever its selector prefers. On the API 37 emulator that is 1856x1392 alone, where
     * HIGH's bound picks 1280x720. Held to the same sizes, a still that keeps no frames beside
     * analysis (see {@link #getCaptureMode}) comes out the size it would have been without the
     * analysis. A JPEG up to the camera's largest is guaranteed beside a preview and analysis.</p>
     *
     * @return empty where it is held to none
     */
    @MainThread
    @OptIn(markerClass = ExperimentalZeroShutterLag.class)
    @NonNull private List<Size> sizesBesideAnalysis(
            @NonNull CameraInfo cameraInfo, @NonNull CameraView.PictureFormat format) {
        if (getCaptureMode(cameraInfo, format, false /* analyzing */,
                false /* throughPhotoMode */) != ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG) {
            return Collections.emptyList();
        }
        return keptFrameSizes(cameraInfo);
    }

    /**
     * The sizes CameraX takes a still from kept frames at: see {@link #reprocessedSizes}.
     *
     * @return empty where they cannot be told
     */
    @MainThread
    @NonNull private List<Size> keptFrameSizes(@NonNull CameraInfo cameraInfo) {
        // Frames are reprocessed from API 23, which is where CameraX starts keeping them.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return Collections.emptyList();
        }
        CameraCharacteristics camera = cameraCharacteristics(cameraInfo);
        if (camera == null) {
            return Collections.emptyList();
        }
        List<CameraCharacteristics> physicalCameras = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            for (String id : camera.getPhysicalCameraIds()) {
                physicalCameras.add(characteristicsOf(id));
            }
        }
        return reprocessedSizes(camera, physicalCameras);
    }

    /**
     * The sizes a camera reprocesses a kept frame at, worked out as CameraX works them out for
     * zero shutter lag: the camera's own PRIVATE input sizes or, behind a logical camera, the
     * ones every physical camera takes as PRIVATE input and reprocesses to a JPEG.
     *
     * @param physicalCameras the cameras behind a logical one, null where one cannot be read
     * @return empty where there are none, which leaves a still to its selector
     */
    @AnyThread
    @RequiresApi(Build.VERSION_CODES.M)
    @NonNull static List<Size> reprocessedSizes(@NonNull CameraCharacteristics camera,
            @NonNull List<CameraCharacteristics> physicalCameras) {
        if (physicalCameras.isEmpty()) {
            return privateInputSizes(
                    camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
        }
        Set<Size> shared = null;
        for (CameraCharacteristics physical : physicalCameras) {
            List<Size> sizes = physical != null && reprocessesToJpeg(physical)
                    ? privateInputSizes(physical.get(
                            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
                    : Collections.emptyList();
            if (shared == null) {
                shared = new LinkedHashSet<>(sizes);
            } else {
                shared.retainAll(sizes);
            }
            if (shared.isEmpty()) {
                return Collections.emptyList();
            }
        }
        return new ArrayList<>(shared);
    }

    /** Whether a camera reprocesses a PRIVATE frame, and can write the result as a JPEG. */
    @RequiresApi(Build.VERSION_CODES.M)
    private static boolean reprocessesToJpeg(@NonNull CameraCharacteristics camera) {
        int[] capabilities = camera.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        StreamConfigurationMap map =
                camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null || !contains(capabilities,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING)) {
            return false;
        }
        try {
            return contains(map.getValidOutputFormatsForInput(ImageFormat.PRIVATE),
                    ImageFormat.JPEG);
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    /** The PRIVATE input sizes a map lists, or none. */
    @RequiresApi(Build.VERSION_CODES.M)
    @NonNull private static List<Size> privateInputSizes(@Nullable StreamConfigurationMap map) {
        Size[] sizes = map == null ? null : map.getInputSizes(ImageFormat.PRIVATE);
        return sizes == null ? Collections.emptyList() : Arrays.asList(sizes);
    }

    private static boolean contains(@Nullable int[] values, int value) {
        if (values == null) return false;
        for (int candidate : values) {
            if (candidate == value) return true;
        }
        return false;
    }

    /**
     * The candidates a still held to some sizes may take, in the order its selector put them. All
     * of them where it may take none of them, which is what CameraX does: it then takes the still
     * without kept frames, at whatever size the selector prefers.
     */
    @AnyThread
    @NonNull static List<Size> heldTo(@NonNull List<Size> candidates, @NonNull List<Size> sizes) {
        List<Size> held = new ArrayList<>();
        for (Size candidate : candidates) {
            if (sizes.contains(candidate)) held.add(candidate);
        }
        return held.isEmpty() ? candidates : held;
    }

    /**
     * How a still is sized for a quality.
     *
     * <p>MAX takes the largest picture the camera gives. Without a ratio asked for, that is the
     * largest of any shape: where outputs take the view's shape, the view port crops every one of
     * them to it, and a crop of the whole sensor holds more than a frame already cut to that
     * shape. With a ratio, nothing crops the still, so it is the largest of that ratio, in the
     * order CameraX gives the sizes: that ratio first, largest first. The higher-resolution mode
     * adds the sizes a camera only delivers slowly, which is the trade a MAX picture makes.</p>
     *
     * @param keepsRatio whether a ratio was asked for: 4:3, 16:9, or 1:1, which is cut from 4:3
     */
    @NonNull static ResolutionSelector imageResolutionSelector(
            @NonNull CameraView.Quality quality, @NonNull AspectRatioStrategy aspectRatioStrategy,
            boolean keepsRatio) {
        return imageResolutionSelector(quality, aspectRatioStrategy, Collections.emptyList(),
                keepsRatio);
    }

    /**
     * How a still is sized for a quality, held to some sizes where it is: see
     * {@link #sizesBesideAnalysis}.
     *
     * @param heldTo the only sizes the still may take, or none to leave it to its quality
     * @param keepsRatio whether a ratio was asked for: 4:3, 16:9, or 1:1, which is cut from 4:3
     */
    @NonNull static ResolutionSelector imageResolutionSelector(@NonNull CameraView.Quality quality,
            @NonNull AspectRatioStrategy aspectRatioStrategy, @NonNull List<Size> heldTo,
            boolean keepsRatio) {
        ResolutionSelector.Builder builder =
                new ResolutionSelector.Builder().setAspectRatioStrategy(aspectRatioStrategy);
        if (quality == CameraView.Quality.MAX) {
            return builder
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .setResolutionFilter((sizes, rotationDegrees) ->
                            heldTo(keepsRatio ? sizes : largestFirst(sizes), heldTo))
                    .setAllowedResolutionMode(
                            ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    .build();
        }
        Size bound = imageBound(quality);
        return builder
                .setResolutionStrategy(new ResolutionStrategy(imageTargetSize(quality),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .setResolutionFilter((sizes, rotationDegrees) ->
                        heldTo(withinBoundFirst(sizes, bound), heldTo))
                .build();
    }

    /**
     * The sizes no larger than a bound either way, in the order CameraX gave them, then the rest.
     *
     * <p>CameraX prefers the shape the aspect ratio strategy asks for over the bound, so a LOW
     * picture on a camera with no small size of that shape came out at the next size of it up -
     * 1280x720 where 640x480 is listed. Camera2 holds every quality to its bound first, and so
     * does this; the rest stay as a fallback for a camera with nothing that small.</p>
     */
    @NonNull static List<Size> withinBoundFirst(@NonNull List<Size> sizes, @NonNull Size bound) {
        List<Size> within = new ArrayList<>();
        List<Size> beyond = new ArrayList<>();
        for (Size size : sizes) {
            (fits(size, bound) ? within : beyond).add(size);
        }
        within.addAll(beyond);
        return within;
    }

    /** The largest a still may be at a quality below MAX, the bound Camera2 holds it to. */
    @NonNull static Size imageBound(@NonNull CameraView.Quality quality) {
        switch (quality) {
            case HIGH: return new Size(1920, 1080);
            case MEDIUM: return new Size(1280, 720);
            case LOW:
            default: return new Size(640, 480);
        }
    }

    /** The sizes by area, largest first, which is the order CameraX then tries them in. */
    @NonNull static List<Size> largestFirst(@NonNull List<Size> sizes) {
        List<Size> sorted = new ArrayList<>(sizes);
        Collections.sort(sorted, (a, b) -> Long.compare(
                (long) b.getWidth() * b.getHeight(), (long) a.getWidth() * a.getHeight()));
        return sorted;
    }

    /** The bound a still is held to at every quality but MAX, which has none. */
    @NonNull static Size imageTargetSize(@NonNull CameraView.Quality quality) {
        switch (quality) {
            case HIGH: return new Size(1920, 1080);
            case MEDIUM: return new Size(1280, 720);
            case LOW:
            default: return new Size(720, 480);
        }
    }

    /**
     * The shape a still or a recording is chosen in: the ratio asked for, or else the view's, as
     * the preview's is.
     */
    @NonNull private AspectRatioStrategy getOutputAspectRatioStrategy() {
        int ratio = recorderAspectRatio();
        if (ratio == AspectRatio.RATIO_4_3) {
            return AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY;
        }
        if (ratio == AspectRatio.RATIO_16_9) {
            return AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY;
        }
        return getAspectRatioStrategy();
    }

    /**
     * The Recorder for a recording, in a shape. Beside another camera no larger than FHD, inside
     * the s1440p the concurrent stream combinations promise. An HDR recording is left to CameraX's
     * own codec, the HEVC HDR video is played in. A time-lapse is recorded apart: see
     * {@link #startOwnRecording}.
     */
    @NonNull private Recorder createRecorder(int aspectRatio, @Nullable CameraInfo cameraInfo) {
        Recorder.Builder recorderBuilder = newRecorderBuilder().setQualitySelector(mBesideOthers
                ? QualitySelector.from(Quality.FHD,
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))
                : createQualitySelector()).setAspectRatio(aspectRatio);
        boolean hdr = cameraInfo != null
                && !DynamicRange.SDR.equals(selectedDynamicRange(cameraInfo));
        CameraView.VideoCodec codec = hdr ? CameraView.VideoCodec.AUTO : videoCodec();
        applyVideoFormat(recorderBuilder, codec,
                VideoFormats.clampBitRate(codec, getVideoBitRate()));
        return recorderBuilder.build();
    }

    /** The use case a Recorder records through, as this camera is set up. */
    @NonNull private VideoCapture<Recorder> createVideoCapture(@NonNull Recorder recorder,
            @Nullable CameraInfo cameraInfo) {
        VideoCapture.Builder<Recorder> videoBuilder = new VideoCapture.Builder<>(recorder)
                .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                .setTargetRotation(getTargetRotation());
        applyLens(videoBuilder, lensIdFor(cameraInfo));
        int frameRate = steadyFrameRate();
        if (frameRate > 0) {
            // Held steady, rather than slowed in the dark, to the rate the file is written at.
            videoBuilder.setTargetFrameRate(new Range<>(frameRate, frameRate));
        }
        if (cameraInfo != null) {
            videoBuilder.setDynamicRange(recordingRange(cameraInfo));
            if (wantsVideoStabilization(cameraInfo)
                    && CameraInfoAnswers.videoCapabilities(cameraInfo).isStabilizationSupported()) {
                videoBuilder.setVideoStabilizationEnabled(true);
            }
            applyOisData(videoBuilder, cameraInfo);
        }
        applyCaptureOptions(videoBuilder, cameraInfo);
        applyFrameTimes(videoBuilder);
        return videoBuilder.build();
    }

    /** CameraX's name for the ratio asked for, or its default where none was. */
    private int recorderAspectRatio() {
        return recorderAspectRatio(getAspectRatio());
    }

    /** CameraX's name for a ratio, or its default for AUTO and VIEW. */
    @VisibleForTesting
    static int recorderAspectRatio(@NonNull CameraView.AspectRatio aspectRatio) {
        switch (aspectRatio) {
            case RATIO_4_3:
            case RATIO_1_1:
                // A square is cropped from a 4:3 picture.
                return AspectRatio.RATIO_4_3;
            case RATIO_16_9:
                return AspectRatio.RATIO_16_9;
            default:
                return AspectRatio.RATIO_DEFAULT;
        }
    }

    @NonNull private AspectRatioStrategy getAspectRatioStrategy() {
        int width = Math.max(getWidth(), getHeight());
        int height = Math.min(getWidth(), getHeight());
        if (width > 0 && height > 0 && (float) width / height > 1.55f) {
            return AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY;
        }
        return AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY;
    }

    /**
     * The lens, through the camera's own photo mode while one is on. Only a bind of a preview and
     * a still runs one: a recording, a stream or analysis already bound keeps the ordinary
     * camera, as a photo mode refuses to start beside them.
     */
    @NonNull private CameraSelector getCameraSelector() {
        CameraSelector selector = selectorFor(mLensFacing);
        mBindsOwnPhotoMode = false;
        int photoMode = getOwnPhotoMode();
        ExtensionsManager manager = mExtensionsManager;
        if (photoMode != CameraView.PhotoMode.NONE && manager != null && mVideoCapture == null
                && mFrameAnalyzer == null && mSurfaceProviders.isEmpty()) {
            try {
                int extensionMode = toExtensionMode(photoMode);
                if (manager.isExtensionAvailable(selector, extensionMode)) {
                    CameraSelector extension =
                            manager.getExtensionEnabledCameraSelector(selector, extensionMode);
                    mBindsOwnPhotoMode = true;
                    return extension;
                }
            } catch (IllegalArgumentException | IllegalStateException error) {
                Log.w(TAG, "Unable to run the camera's photo mode " + photoMode, error);
            }
        }
        return selector;
    }

    /**
     * Asks, off the main thread, what a bind asks of each lens in the photo mode just bound, so
     * that a lens switch finds the answers kept. In a mode of the camera's own, CameraX answers
     * by reading the mode's characteristics over binder, and the first bind of a lens in a mode
     * would otherwise ask on the main thread.
     */
    @MainThread
    private void askAheadInPhotoMode(@NonNull ProcessCameraProvider provider) {
        ExtensionsManager manager = mExtensionsManager;
        if (!mBindsOwnPhotoMode || manager == null) return;
        int extensionMode = toExtensionMode(getOwnPhotoMode());
        CHARACTERISTICS_EXECUTOR.execute(() -> {
            for (int lensFacing : new int[] {
                    CameraSelector.LENS_FACING_BACK, CameraSelector.LENS_FACING_FRONT}) {
                try {
                    CameraSelector selector = selectorFor(lensFacing);
                    if (!manager.isExtensionAvailable(selector, extensionMode)) continue;
                    // The CameraInfo a bind through this selector hands back.
                    CameraInfo info = provider.getCameraInfo(
                            manager.getExtensionEnabledCameraSelector(selector, extensionMode));
                    CameraInfoAnswers.camera2(info);
                    CameraInfoAnswers.zoomState(info);
                    CameraInfoAnswers.previewCapabilities(info);
                    CameraInfoAnswers.videoCapabilities(info);
                } catch (RuntimeException error) {
                    // The bind asks again, and reports what goes wrong.
                    if (DEBUG) Log.d(TAG, "Camera cannot say ahead what its mode offers", error);
                }
            }
        });
    }

    @NonNull private static CameraSelector selectorFor(int lensFacing) {
        return new CameraSelector.Builder().requireLensFacing(lensFacing).build();
    }

    /** The flash strategy a still is taken with: OFF while a photo mode is on. */
    @NonNull private CameraView.Flash getEffectiveFlash() {
        return isPhotoModeOn() ? CameraView.Flash.OFF : getFlash();
    }

    private int getFlashMode() {
        switch (getEffectiveFlash()) {
            case ON: return ImageCapture.FLASH_MODE_ON;
            case OFF: return ImageCapture.FLASH_MODE_OFF;
            case AUTO:
            default: return ImageCapture.FLASH_MODE_AUTO;
        }
    }

    /**
     * MAX waits for the best frame. Below it, a picture is a frame the camera already has where
     * it keeps them, which CameraX itself gives up whenever the flash is on or on auto.
     *
     * <p>RAW never comes from the buffer: CameraX takes such a picture by reprocessing a kept
     * frame, and a reprocessed capture writes only JPEG or YUV, never a RAW_SENSOR frame.</p>
     *
     * <p>A drawn still is taken like any other. The still is not one of the effect's outputs, so
     * the frames kept for it are the still's own, and the picture is drawn after it is taken.
     * Taken otherwise, it would not be the picture the camera takes undrawn: on the API 37
     * emulator CameraX keeps frames at 1856x1392 and takes a picture without them at 1280x720.</p>
     *
     * <p>A still beside analysis is taken that way too where the camera promises the surfaces
     * frames are kept and reprocessed through beside a preview and analysis, which is FULL and
     * above. Below that it keeps no frames, and is held to the sizes kept frames would hold it to
     * instead (see {@link #sizesBesideAnalysis}), so it is no smaller for it.</p>
     *
     * <p>A still through the camera's own photo mode keeps no frames either, since CameraX
     * refuses to build that session with them.</p>
     *
     * @param analyzing whether analysis is bound beside the still
     * @param throughPhotoMode whether the bind runs the camera's own photo mode
     */
    @OptIn(markerClass = ExperimentalZeroShutterLag.class)
    private int getCaptureMode(@NonNull CameraInfo cameraInfo,
            @NonNull CameraView.PictureFormat format, boolean analyzing,
            boolean throughPhotoMode) {
        // Kept frames are the preview's, held to its exposure time, so a manual exposure's
        // picture is taken anew.
        boolean keepsFrames = !throughPhotoMode && cameraInfo.isZslSupported()
                && !isExposureManual()
                && (!analyzing || keepsFramesBesideAnalysis(hardwareLevel(cameraInfo)))
                && keptFramesFit(getQuality(), keptFrameSizes(cameraInfo))
                && (format != CameraView.PictureFormat.ULTRA_HDR || !writesUltraHdr(cameraInfo)
                        || reprocessesIntoUltraHdr(cameraInfo));
        return captureMode(getQuality(), keepsFrames, format);
    }

    /**
     * Whether a still at a quality may be taken from kept frames. CameraX takes it at a size the
     * frames are reprocessed at, whatever its selector asks for, so below MAX only where one of
     * those is within the quality's bound: on the API 37 emulator they are 1856x1392 alone, and a
     * LOW picture taken from them came out at that size, where Camera2 holds LOW to 640x480.
     * Taken without them, the still keeps its bound as on Camera2.
     *
     * @param keptSizes the sizes frames are reprocessed at, or none where that cannot be told
     */
    @AnyThread
    static boolean keptFramesFit(@NonNull CameraView.Quality quality,
            @NonNull List<Size> keptSizes) {
        if (quality == CameraView.Quality.MAX || keptSizes.isEmpty()) {
            return true;
        }
        Size bound = imageBound(quality);
        for (Size size : keptSizes) {
            if (fits(size, bound)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the camera turns a kept frame into an Ultra HDR picture, which is how zero shutter
     * lag would take one. A camera can keep frames and write Ultra HDR, yet not reprocess the one
     * into the other: the API 37 emulator fails the camera when asked ("Reprocess request with
     * input format: 0x22 to output format: 0x36 not supported").
     */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static boolean reprocessesIntoUltraHdr(@NonNull CameraInfo cameraInfo) {
        if (Build.VERSION.SDK_INT < 34) {
            return false;
        }
        int[] outputs;
        try {
            StreamConfigurationMap map = CameraInfoAnswers.camera2(cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            outputs = map == null ? null : map.getValidOutputFormatsForInput(ImageFormat.PRIVATE);
        } catch (RuntimeException | LinkageError error) {
            // A camera that takes no PRIVATE input says so by throwing.
            if (DEBUG) Log.d(TAG, "Camera cannot say what it reprocesses kept frames into", error);
            outputs = null;
        }
        return reprocessesInto(outputs, ImageFormat.JPEG_R);
    }

    /**
     * Whether a camera's outputs for a kept frame include a format.
     *
     * @param outputs what the camera reprocesses a PRIVATE frame into, or null if it cannot say
     */
    @AnyThread
    static boolean reprocessesInto(@Nullable int[] outputs, int format) {
        if (outputs == null) {
            return false;
        }
        for (int output : outputs) {
            if (output == format) {
                return true;
            }
        }
        return false;
    }

    /** Whether a size is no larger than a bound either way, turned to match it. */
    @AnyThread
    static boolean fits(@NonNull Size size, @NonNull Size bound) {
        return Math.max(size.getWidth(), size.getHeight())
                        <= Math.max(bound.getWidth(), bound.getHeight())
                && Math.min(size.getWidth(), size.getHeight())
                        <= Math.min(bound.getWidth(), bound.getHeight());
    }

    /**
     * Whether a camera at a hardware level promises a reprocessable session that holds a
     * preview, analysis and a JPEG: the frames zero shutter lag keeps in, and the PRIVATE preview,
     * YUV analysis and JPEG out. CameraDevice lists that combination for FULL and above only.
     *
     * @param hardwareLevel the camera's INFO_SUPPORTED_HARDWARE_LEVEL, or null if unknown
     */
    @AnyThread
    static boolean keepsFramesBesideAnalysis(@Nullable Integer hardwareLevel) {
        return hardwareLevel != null
                && (hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL
                        || hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3);
    }

    /** The camera's hardware level, or null if it cannot say. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private static Integer hardwareLevel(@NonNull CameraInfo cameraInfo) {
        try {
            return CameraInfoAnswers.camera2(cameraInfo).getCameraCharacteristic(
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        } catch (RuntimeException | LinkageError error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its hardware level", error);
            return null;
        }
    }

    /**
     * See {@link #getCaptureMode}.
     *
     * @param zslSupported whether the camera keeps frames to take a picture from
     */
    @OptIn(markerClass = ExperimentalZeroShutterLag.class)
    static int captureMode(@NonNull CameraView.Quality quality, boolean zslSupported,
            @NonNull CameraView.PictureFormat format) {
        if (quality == CameraView.Quality.MAX) {
            return ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY;
        }
        return zslSupported && !writesRaw(format)
                ? ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
                : ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY;
    }

    private int getTargetRotation() {
        switch (getDisplayRotation()) {
            case 90: return Surface.ROTATION_90;
            case 180: return Surface.ROTATION_180;
            case 270: return Surface.ROTATION_270;
            case 0:
            default: return Surface.ROTATION_0;
        }
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    @Override
    protected LensGeometry getLensGeometry() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return null;
        }
        Camera2CameraInfo info = CameraInfoAnswers.camera2(camera.getCameraInfo());
        return LensGeometry.ofCamera2(
                info.getCameraCharacteristic(
                        CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS),
                info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
                info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE),
                info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                getZoomRatio());
    }

    @Override
    protected int getSensorOrientation() {
        Camera camera = mActiveCamera;
        return camera == null ? mSensorOrientation : camera.getCameraInfo().getSensorRotationDegrees();
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @Override
    protected boolean isCameraClockRealtime() {
        Camera camera = mActiveCamera;
        if (camera == null) {
            return false;
        }
        Integer source = CameraInfoAnswers.camera2(camera.getCameraInfo()).getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        return source != null
                && source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
    }

    @Override protected int getRelativeCameraOrientation() {
        return getRelativeImageOrientation(getDisplayRotation(), getSensorOrientation(), mFrontFacing, false);
    }

    /**
     * Binds the stream beside whatever is bound. During a recording, frames to analyze are fed
     * with copies while it runs, and other streams wait for it to end; see
     * {@link #copyStreamsUnderRecording}.
     */
    @Override protected void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
        if (surfaceProvider == null) return;
        runOnMainThread(() -> {
            if (!mSurfaceProviders.add(surfaceProvider)) return;
            if (isRecordingUnderWay()) {
                mStreamsAttachedDuringRecording.add(surfaceProvider);
                copyStreamsUnderRecording();
                return;
            }
            if (mOpenRequested && !mPaused
                    && mCameraProvider != null && !reconcileUseCases(false)) {
                mSurfaceProviders.remove(surfaceProvider);
                reconcileUseCases(false);
                Log.e(TAG, "Device rejected the additional CameraX stream");
            }
        });
    }

    /**
     * Waits for CameraX to release the preview surfaces it holds, which it does on its own
     * schedule after the unbind. A capture session it was still configuring when the camera closed
     * goes on configuring with them: their texture released under it fails that session, and
     * CameraX reports the failure as a stream configuration error against the camera's next bind,
     * which would have the camera given up on as it reopens.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Override
    protected void runOnceClosed(@NonNull Runnable closed) {
        mDisplaySurfaceReleases.whenReleased(closed);
    }

    /**
     * Detaches the surface, then waits for CameraX to release it: CameraX lets go of a surface
     * after its use case is unbound, on its own schedule, and the stream closes it once told.
     */
    @Override protected void detachSurface(@NonNull VideoRecorder.SurfaceProvider surfaceProvider,
            @NonNull Runnable released) {
        detachSurface(surfaceProvider);
        mStreamSurfaceReleases.whenReleased(surfaceProvider, released);
    }

    @Override protected void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
        if (surfaceProvider == null) return;
        runOnMainThread(() -> {
            if (!mSurfaceProviders.remove(surfaceProvider)) return;
            if (mStreamsAttachedDuringRecording.remove(surfaceProvider)) {
                // It has no output of its own; at most, copies are written into it.
                GlFrameFeed feed = mGlFeed;
                if (feed != null && feed.stream() == surfaceProvider) stopCopying();
                return;
            }
            if (!detachStreamAnalysis(surfaceProvider)) return;
            Preview streamPreview = mBoundStreamPreviews.remove(surfaceProvider);
            if (streamPreview != null && mBoundSessionConfig != null) {
                // A session bound as a whole lets go of none of its use cases on its own, so it
                // is bound again without the stream.
                reconcileUseCases(false);
                return;
            }
            if (streamPreview != null && mCameraProvider != null) {
                try {
                    mCameraProvider.unbind(streamPreview);
                    mBoundUseCases.remove(streamPreview);
                    mState = State.OPEN;
                    publishSnapshot();
                } catch (RuntimeException error) {
                    Log.w(TAG, "Unable to unbind the CameraX stream Preview", error);
                    reconcileUseCases(false);
                    return;
                }
            }
            if (mSurfaceProviders.isEmpty() && isStabilizationEnabled()
                    && mOpenRequested && !mPaused && !isRecordingUnderWay()) {
                long generation = mGeneration;
                mMainHandler.postDelayed(() -> {
                    if (generation == mGeneration && mSurfaceProviders.isEmpty()
                            && mOpenRequested && !mPaused && !isRecordingUnderWay()) {
                        reconcileUseCases(false);
                    }
                }, STREAM_RECONFIGURE_DELAY_MILLIS);
            }
        });
    }

    /**
     * Stops the analysis feeding a stream that is going, if one does. Outside a recording it is
     * unbound too; a recording keeps it bound, idle, until the bind made once the recording ends,
     * because unbinding it would rebuild the session the recording runs in.
     *
     * @return false if unbinding it failed and the use cases were bound again instead
     */
    @MainThread
    private boolean detachStreamAnalysis(@NonNull VideoRecorder.SurfaceProvider surfaceProvider) {
        StreamAnalysis analysis = mStreamAnalysis;
        if (analysis == null || analysis.stream != surfaceProvider) return true;
        mStreamAnalysis = null;
        analysis.stop();
        if (isRecordingUnderWay() || mCameraProvider == null) return true;
        try {
            mCameraProvider.unbind(analysis.useCase);
            mBoundUseCases.remove(analysis.useCase);
            return true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to unbind the CameraX stream analysis", error);
            reconcileUseCases(false);
            return false;
        }
    }

    @Override public void onLayoutChanged() {
        runOnMainThread(() -> {
            if (mRatioPending) {
                mMainHandler.removeCallbacks(mRatioFallback);
                mMainHandler.postDelayed(mRatioFallback, RATIO_FALLBACK_MILLIS);
            }
            applyPreviewTransform();
            updateFrameEffectOrientation();
            if (mPreview != null) mPreview.setTargetRotation(getTargetRotation());
            if (mImageCapture != null) mImageCapture.setTargetRotation(getTargetRotation());
            if (mImageAnalysis != null) mImageAnalysis.setTargetRotation(getTargetRotation());
            if (mStreamAnalysis != null) {
                mStreamAnalysis.useCase.setTargetRotation(getTargetRotation());
            }
            if (mVideoCapture != null) mVideoCapture.setTargetRotation(getTargetRotation());
        });
    }

    /**
     * Rebinds the use cases for the size the view settled at.
     *
     * <p>CameraX resolves the resolution of every use case when they are bound, so a new size is
     * only honoured by binding them again - which tears down and reconfigures the capture
     * session. That is the one thing here that cannot happen per layout pass, and the reason this
     * is separate from {@link #onLayoutChanged}: a rotation or a foldable opening delivers a run
     * of sizes, and the transform applied on each of them keeps the preview honest until the last
     * one arrives.</p>
     */
    @Override public void onLayoutSettled() {
        runOnMainThread(() -> {
            int width = getWidth();
            int height = getHeight();
            if (width <= 0 || height <= 0
                    || (!mRatioPending && width == mLastWidth && height == mLastHeight)) return;
            mRatioPending = false;
            mMainHandler.removeCallbacks(mRatioFallback);
            mLastWidth = width;
            mLastHeight = height;
            if (!mOpenRequested || mPaused || isRecordingUnderWay()) return;
            // Unbinding an ImageCapture aborts the capture in flight, so the rebind waits for it.
            if (isCapturing()) {
                mSizeRebindPending = true;
                return;
            }
            reconcileUseCases(true);
        });
    }

    /** Rebinds for a size that settled while a capture was in flight, if one did. */
    private void rebindForSettledSize() {
        if (!mSizeRebindPending) return;
        mSizeRebindPending = false;
        if (mOpenRequested && !mPaused && !isRecordingUnderWay() && !isCapturing()) {
            reconcileUseCases(true);
        }
    }

    private void applyPreviewTransform() {
        Size resolution = mPreviewResolution;
        SurfaceRequest.TransformationInfo information = mTransformationInfo;
        if (resolution == null || information == null) return;
        Matrix equivalent = null;
        Size shownResolution = mShownPreviewResolution;
        SurfaceRequest.TransformationInfo shown = mShownTransformationInfo;
        if (shownResolution != null && shown != null && !shownResolution.equals(resolution)) {
            // A rebind can hand the preview a buffer of another size. What the old one showed
            // is found in the new one through the sensor, so the preview carries on from there.
            Rect crop = CameraXMath.cropInAnotherBuffer(shown.getCropRect(),
                    shown.getSensorToBufferTransform(), information.getSensorToBufferTransform());
            if (crop != null) {
                equivalent = CameraXMath.createTextureTransform(
                        resolution, crop, information.getRotationDegrees(),
                        information.isMirroring(), information.hasCameraTransform(),
                        getSensorOrientation(), getWidth(), getHeight());
            }
        }
        mShownPreviewResolution = resolution;
        mShownTransformationInfo = information;
        setPreviewTransform(CameraXMath.createTextureTransform(
                resolution, information.getCropRect(), information.getRotationDegrees(),
                information.isMirroring(), information.hasCameraTransform(),
                getSensorOrientation(), getWidth(), getHeight()),
                equivalent, resolution.getWidth(), resolution.getHeight());
    }

    /** Returns whether an atomic CameraX bind is active; used only by device validation. */
    boolean isCameraBoundForTesting() {
        return mActiveCamera != null && !mBoundUseCases.isEmpty();
    }

    /** How many binds have been started, which every rebind moves on; used only by tests. */
    long bindGenerationForTesting() {
        return mGeneration;
    }

    /** The flash mode the bound still capture would use, or -1 for none; used only by tests. */
    int imageCaptureFlashModeForTesting() {
        return mImageCapture == null ? -1 : mImageCapture.getFlashMode();
    }

    private void runOnMainThread(@NonNull Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) action.run();
        else mMainHandler.post(action);
    }
}