package com.xlythe.view.camera.legacy;

import android.Manifest;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.media.AudioDeviceInfo;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import com.xlythe.view.camera.Barcode;
import com.xlythe.view.camera.Burst;
import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraErrors;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.DrawnPictures;
import com.xlythe.view.camera.ExifCaptureParameters;
import com.xlythe.view.camera.Face;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.LensGeometry;
import com.xlythe.view.camera.MeteringAreas;
import com.xlythe.view.camera.MicrophoneDirections;
import com.xlythe.view.camera.OpenCameras;
import com.xlythe.view.camera.PermissionChecker;
import com.xlythe.view.camera.PictureCrop;
import com.xlythe.view.camera.PreviewBarcodeScanner;
import com.xlythe.view.camera.TransformMath;
import com.xlythe.view.camera.VideoFormats;
import com.xlythe.view.camera.ZoomMath;
import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.TimeLapse;
import com.xlythe.view.camera.stream.MotionPhotoRecorder;
import com.xlythe.view.camera.stream.VideoRecorder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import androidx.annotation.AnyThread;
import androidx.annotation.ChecksSdkIntAtLeast;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.collection.ArrayMap;
import androidx.core.content.ContextCompat;

@RestrictTo(RestrictTo.Scope.LIBRARY)
public class LegacyCameraModule extends ICameraModule {
    /**
     * How long a burst waits for the restarted preview to show a frame before it asks for the
     * next picture anyway, for a view that is not drawing.
     */
    @VisibleForTesting
    static final long PREVIEW_FRAME_TIMEOUT_MILLIS = 300;

    /** No camera chosen yet, which is not the same as camera zero. */
    private static final int INVALID_CAMERA_ID = -1;

    /**
     * How much resolution matching the preview's shape may cost, as on Camera2. A real difference
     * in shape costs about a third at most, 4:3 against 16:9.
     */
    private static final double MIN_MATCHED_PIXEL_FRACTION = 0.5;

    /**
     * The heights of the standard video qualities below 4K, tallest first. A recording of the
     * view's shape keeps more lines than the one below its quality's.
     */
    private static final int[] STANDARD_LINES = {1080, 720, 480, 240};

    /**
     * The slowest the preview may run, in frames per second times 1000 as the old API counts
     * them: frames no longer than 1/15 s, which a dim scene may still use to gather light.
     */
    @VisibleForTesting
    static final int MIN_PREVIEW_FPS = 15_000;

    /** The fastest preview chosen: 30 fps, as phones preview, not a high-speed range. */
    @VisibleForTesting
    static final int MAX_PREVIEW_FPS = 30_000;

    /** Orders sizes by how many pixels they hold. */
    private static final Comparator<Point> BY_AREA = (a, b) -> Long.signum(area(a) - area(b));

    /** Which of the device's cameras is selected, as an index into Camera.getNumberOfCameras. */
    private int mActiveCamera = INVALID_CAMERA_ID;

    /** The open camera, or null when none is open - including after a failed open. */
    private Camera mCamera;

    /** The preview size chosen for the open camera, or null when no camera is open. */
    @Nullable private Camera.Size mPreviewSize;

    /**
     * The preview's own size while a recording runs at another, to go back to when it stops; null
     * when no recording moved the preview.
     */
    @Nullable private Camera.Size mPreviewSizeBeforeRecording;

    /**
     * Whether the open camera is taking a picture, from the call until its JPEG arrives. The
     * camera keeps one picture callback, which every call replaces, even one it then refuses: a
     * second picture asked for meanwhile takes the first one's JPEG, or leaves neither answered.
     */
    private boolean mTakingPicture;

    /** Whether the shutter has fired for the picture being taken. */
    private boolean mPictureExposed;

    /**
     * Whether the open camera takes a picture during a recording it writes itself, without
     * stopping it, as its parameters say. Main thread.
     */
    private boolean mVideoSnapshotSupported;

    /**
     * A camera closed while it finished a picture past its shutter, released once the picture is
     * in; null otherwise. See {@link ICameraModule#close}.
     */
    @Nullable
    private Camera mClosingCamera;

    /** Whether an open waits for {@link #mClosingCamera} to be released, which may be its camera. */
    private boolean mOpenAfterPicture;

    /**
     * Whether an open waits for the cameras closed before it to be released, which may hold its
     * camera. See {@link LegacyCameraCloser}.
     */
    private boolean mOpenAfterRelease;

    /**
     * The pictures and recordings asked for while the camera reopens, oldest first, each taken
     * once it is open again. A renderer that moves the camera's frames and a lens switch both
     * reopen it while the view stays open, so a caller has nothing to wait for (#696). Main thread.
     */
    private final List<HeldCapture> mHeldCaptures = new ArrayList<>();

    /** A picture or recording asked for while the camera reopens. */
    private static final class HeldCapture {
        /** Whether it is a recording rather than a picture. */
        final boolean mVideo;

        /** Asks the reopened camera for it, as the caller asked. Main thread. */
        @NonNull final Runnable mTake;

        HeldCapture(boolean video, @NonNull Runnable take) {
            mVideo = video;
            mTake = take;
        }
    }

    /** Opens the camera an open was waiting to, once the cameras closed before it are released. */
    private final Runnable mOpenOnceReleased = () -> {
        if (mOpenAfterRelease) {
            mOpenAfterRelease = false;
            open();
        }
    };

    /** Gives up on the picture {@link #mClosingCamera} is kept for, if it never comes. */
    private final Runnable mFinishPictureTimeout = () -> {
        if (mClosingCamera == null) {
            return;
        }
        Log.w(TAG, "A closed camera never delivered the picture it was kept open for");
        mTakingPicture = false;
        mPictureExposed = false;
        releaseClosingCamera();
        onImageFailed(new CameraError.Unknown(
                "A closed camera never delivered the picture it was kept open for"));
    };

    /**
     * The zoom, as a ratio. While a camera is open it is the entry of its zoom table the camera is
     * set to; while none is, it is what was asked for, which the next open applies.
     */
    private float mZoomRatio = 1f;

    /** The recorder for a recording in progress, or null when nothing is being recorded. */
    private MediaRecorder mVideoRecorder;
    /**
     * Draws the frames through GL from API 21, while anything draws them or there is another
     * camera to carry a recording on to, for as long as the camera is open, and through a lens
     * switch that carries a recording; null otherwise.
     */
    @Nullable private LegacyEffect mEffect;
    /**
     * The picture asked for last, single or in a burst, which lets the renderer go if the camera
     * never hands it over. Main thread.
     */
    @Nullable private LegacyPictureListener mPictureListener;
    /** Whether GL would not start here, after which the frames are shown as the camera writes. */
    private boolean mGlUnavailable;
    /**
     * Whether the latest recording was drawn through {@link #mEffect}, which writes a front
     * camera's frames mirrored as the preview shows them.
     */
    private boolean mRecordingThroughGl;
    /**
     * Which frames a time-lapse drawn through {@link #mEffect} keeps, and when each plays, while
     * one is recording; null otherwise. Main thread.
     */
    @Nullable private TimeLapse mRecordingTimeLapse;
    /**
     * The maximum duration, in milliseconds of video, where this module ends the recording at it
     * rather than the recorder; 0 where the recorder does, or there is none. Main thread.
     */
    private long mOwnDurationLimitMillis;
    /**
     * How long is left, in milliseconds of recording, until {@link #mOwnDurationLimitReached}
     * ends the recording, as of {@link #mLimitCountedFrom}. The time paused does not count. Main
     * thread.
     */
    private long mLimitRemainingMillis;
    /**
     * When the recording last started or resumed, in milliseconds on the uptime clock, from which
     * the time left until the limit is counted down. Main thread.
     */
    private long mLimitCountedFrom;
    /** Ends a recording whose maximum duration this module keeps, once it is reached. */
    private final Runnable mOwnDurationLimitReached = () -> {
        Log.w(TAG, "Max duration for recording reached");
        if (mRecordingTimeLapse != null) {
            // The renderer kept no frame past the limit, so the stop comes after the last.
            finishLimitedRecording();
        } else if (isRecording()) {
            // The recorder still runs, so this is an ordinary stop, at the video's last frame.
            stopRecording();
        }
    };

    /** Whether {@link #mVideoRecorder} is paused. */
    private boolean mRecordingPaused;

    /**
     * The size the recorder drawn through {@link #mEffect} was set to, in the sensor's
     * orientation; null while no recording is drawn.
     */
    @Nullable private Point mRecordedSize;

    /** The turn the recording drawn through {@link #mEffect} is tagged with. */
    private int mRecordingOrientation;

    /**
     * The display's rotation when the recording drawn through {@link #mEffect} started, which a
     * camera it is carried on to has its frames turned for, to match the file's tag.
     */
    private int mRecordingDisplayRotation;

    /**
     * Whether a lens switch is carrying the recording on to the next camera, so closing this one
     * leaves the recording and the renderer drawing it running. Main thread.
     */
    private boolean mCarryingRecording;

    /** Whether the platform's click is silenced so the library can play the app's sound. */
    private volatile boolean mPlaysOwnClick;

    /**
     * Whether the platform clicks for every picture of the running burst, its click not silenced,
     * which then stands in for the burst's loop.
     */
    private boolean mBurstClicks;

    /** Where the recording in progress is being written. */
    private File mVideoFile;

    /** What a stream does with each preview frame, or null while nothing is streamed. */
    @Nullable private Camera.PreviewCallback mStreamCallback;

    /** Where preview frames go for a sweep, or null while none is running. */
    @Nullable private PreviewFrameListener mPreviewFrameListener;

    /**
     * The buffers the preview callback's frames are written into, or null while no callback is
     * set. A new set is made each time the callback is.
     */
    @Nullable private LegacyCallbackBuffers mCallbackBuffers;

    /**
     * Scans the preview frames for barcodes while the barcode scanner runs, or null. Typed as an
     * Object because its class needs ML Kit and API 21, neither of which an app on the core build
     * need have.
     */
    @Nullable private Object mBarcodeScanner;

    /** The surfaces handed out for streaming, each with the holder that feeds it. */
    private final Map<VideoRecorder.SurfaceProvider, LegacySurfaceHolder> mSurfaceProviders = new ArrayMap<>();

    /** The frame streams fed from the preview callback, each by its feed. Main thread only. */
    private final Map<VideoRecorder.SurfaceProvider, LegacyFrameFeed> mFrameFeeds =
            new ArrayMap<>();

    /**
     * Runs work on the main thread: the wait for a burst's next preview frame, and each retry of a
     * busy camera.
     */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /**
     * The longest the preview callback waits after a recording for it to be reported: a
     * recording's file is reported within a second of its stop.
     */
    private static final long CALLBACK_AFTER_RECORDING_MILLIS = 5000;

    /**
     * How long an opened camera's auto-exposure and white balance run before a hold keeps them.
     * This API says nothing of when they settle.
     */
    @VisibleForTesting
    static final long SETTLE_MILLIS = 1000;

    /**
     * Whether the open camera has had time to settle, so that a hold keeps a settled exposure
     * rather than its first guess. Main thread.
     */
    private boolean mSettled;

    /** Whether the open camera has been asked to hold its focus. Main thread. */
    private boolean mFocusHeld;

    /**
     * The metering area of the point last focused on, in {@link CameraView#focus}'s coordinates,
     * where a spot meters, or null for none. Main thread.
     */
    @Nullable
    private Rect mFocusedArea;

    /** Applies whatever is held once the open camera has had time to settle. */
    private final Runnable mSettleRunnable = () -> {
        mSettled = true;
        onLocksChanged();
    };

    /** The burst being taken, or null when none is. */
    @Nullable private Burst mBurst;

    /**
     * The preview frame rate range from before the recording, which its end puts back, or null
     * when none was read. Main thread.
     */
    @Nullable private int[] mFpsRangeBeforeRecording;

    /**
     * Where the burst picture the camera is taking goes, or null between pictures. A camera that
     * closes with one outstanding never delivers it.
     */
    @Nullable private File mBurstFile;

    /** What runs once the preview shows its next frame, or null when nothing waits for one. */
    @Nullable private Runnable mOnPreviewFrame;

    /** Runs {@link #mOnPreviewFrame} when no frame is shown in time. */
    private final Runnable mPreviewFrameTimeout = this::onPreviewFrameShown;

    /** Tries the open again while the camera is busy, on the main thread the open runs on. */
    private final BusyCameraRetry mBusyRetry = new BusyCameraRetry(mHandler);

    /**
     * How this module takes part in the process-wide record of open cameras. The old API streams
     * one camera at a time, so it never shares one and never opens beside another.
     */
    private final OpenCameras.Holder mHolder = new OpenCameras.Holder() {
        @Override
        public void onCompanyChanged(boolean hasCompany) {}

        @Override
        public boolean canShare() {
            return false;
        }

        @Override
        public boolean holdsCamera() {
            return mCamera != null || mBusyRetry.isPending();
        }
    };

    public LegacyCameraModule(CameraView view) {
        super(view);
    }

    /**
     * Whether a camera opens once something already under way finishes: the release of the camera
     * closed before it, a picture that camera is still finishing, or another try at a busy camera.
     */
    @MainThread
    private boolean isReopening() {
        return mOpenAfterRelease || mOpenAfterPicture || mBusyRetry.isPending();
    }

    /** Whether a recording asked for while the camera reopens is waiting for it. */
    @MainThread
    private boolean holdsRecording() {
        for (HeldCapture capture : mHeldCaptures) {
            if (capture.mVideo) {
                return true;
            }
        }
        return false;
    }

    /** Takes what was asked for while the camera reopened, in the order it was asked for. */
    @MainThread
    private void takeHeldCaptures() {
        List<HeldCapture> held = new ArrayList<>(mHeldCaptures);
        mHeldCaptures.clear();
        for (HeldCapture capture : held) {
            capture.mTake.run();
        }
    }

    /** Fails what was asked for while the camera reopened, for a camera that won't open now. */
    @MainThread
    private void failHeldCaptures(@NonNull String reason) {
        List<HeldCapture> held = new ArrayList<>(mHeldCaptures);
        mHeldCaptures.clear();
        for (HeldCapture capture : held) {
            if (capture.mVideo) {
                onVideoFailed(new CameraError.Cancelled(reason));
            } else {
                onImageFailed(new CameraError.Cancelled(reason));
            }
        }
    }

    @Override
    public void open() {
        Log.d(TAG, "onOpen() activeCamera="+getActiveCamera());
        mBusyRetry.cancel();
        if (mClosingCamera != null) {
            // The camera this opens may be the one still finishing a picture, and an old device
            // opens one camera at a time, so it waits for that one to be released.
            mOpenAfterPicture = true;
            return;
        }
        if (LegacyCameraCloser.isReleasing()) {
            // Likewise for a camera closed just before, which is released on a thread of its own.
            mOpenAfterRelease = true;
            LegacyCameraCloser.runOnceReleased(mOpenOnceReleased);
            return;
        }
        openCamera();
    }

    /**
     * Opens the active camera and starts its preview, or tries again shortly if another client
     * still has it.
     */
    @MainThread
    private void openCamera() {
        int cameraId = getActiveCamera();
        // The old API streams one camera at a time, so this is never beside another: the camera
        // service decides, and a busy camera is tried again, as ever.
        OpenCameras.claim(mHolder, String.valueOf(cameraId), Collections.emptySet());
        try {
            mCamera = Camera.open(cameraId);
        } catch (RuntimeException e) {
            if (mightBeBusy(cameraId) && mBusyRetry.retry(this::openCamera)) {
                Log.w(TAG, "Camera " + cameraId + " is unavailable; trying again", e);
                return;
            }
            Log.e(TAG, "Failed to open camera", e);
            mBusyRetry.cancel();
            OpenCameras.release(mHolder);
            // A recording carried on to this camera ends with what it has.
            stopCarriedRecording();
            failHeldCaptures("The camera did not open again");
            // Still refused once the retries run out, a camera that might be busy is held by an
            // app that is keeping it.
            onCameraError(mightBeBusy(cameraId)
                    ? new CameraError.CameraBusy("Camera " + cameraId + " is in use", e) : e);
            return;
        }
        mBusyRetry.cancel();

        try {
            mCamera.setPreviewTexture(getSurfaceTexture());

            Camera.Parameters parameters = mCamera.getParameters();
            mVideoSnapshotSupported = parameters.isVideoSnapshotSupported();
            int cameraOrientation = getRelativeCameraOrientation();
            mCamera.setDisplayOrientation(cameraOrientation);
            mPreviewSizeBeforeRecording = null;
            mPreviewSize = chooseOptimalPreviewSize(parameters.getSupportedPreviewSizes(),
                    parameters.getSupportedPictureSizes(), getWidth(), getHeight(),
                    cameraOrientation % 180 != 0);
            // The emulator's back camera crops each size differently, so its preview shows the
            // part of the scene a recording of the view's shape holds only at the recording's own
            // size.
            if (matchesViewShape() && !isUsingFrontFacingCamera()
                    && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))) {
                CamcorderProfile profile = chooseProfile();
                List<Camera.Size> videoSizes = parameters.getSupportedVideoSizes();
                Point shaped = videoSizes == null ? null : viewShapedVideoSize(
                        toPoints(videoSizes), profile.videoFrameWidth, profile.videoFrameHeight);
                Point recorded = shaped != null ? shaped
                        : new Point(profile.videoFrameWidth, profile.videoFrameHeight);
                for (Camera.Size size : parameters.getSupportedPreviewSizes()) {
                    if (size.width == recorded.x && size.height == recorded.y) {
                        mPreviewSize = size;
                        break;
                    }
                }
            }
            if (wantsEffect()) {
                // Drawn through GL, a recording is cut from the preview's frames.
                mPreviewSize = previewSizeForRecording(parameters.getSupportedPreviewSizes(),
                        mPreviewSize);
            }
            parameters.setPreviewSize(getPreviewWidth(), getPreviewHeight());
            parameters.setPictureFormat(ImageFormat.JPEG);
            parameters.setJpegQuality(stillJpegQuality());
            applyPictureSize(parameters);
            applyFlash(parameters);
            float zoomRatio = applyZoom(parameters, mZoomRatio);
            Integer exposureCompensation = applyExposureCompensation(parameters);
            mSettled = false;
            mFocusHeld = false;
            applyExposureLock(parameters);
            applyMetering(parameters);
            applyWhiteBalance(parameters);
            applyStabilization(parameters);
            mCamera.setParameters(parameters);
            if (exposureCompensation != null) {
                super.setExposureCompensation(exposureCompensation);
            }
            applyPreviewFpsRange(mCamera);
            applyShutterSound();
            transformPreview(getWidth(), getHeight(), getPreviewWidth(), getPreviewHeight(), cameraOrientation);
            SurfaceTexture texture = getSurfaceTexture();
            if (texture != null) {
                // This API streams at its preview size whatever the texture says. The texture is
                // kept at that size too, so a resize leaves its buffers as the other backends'.
                setPreviewBufferSize(this, texture, getPreviewWidth(), getPreviewHeight());
            }

            routePreview();
            mCamera.startPreview();
            holdCarriedFrameRate();
            mHandler.removeCallbacks(mSettleRunnable);
            mHandler.postDelayed(mSettleRunnable, SETTLE_MILLIS);
            onZoomRatioApplied(zoomRatio);
            // A camera reopened for a lens switch is a new camera, with no callback on it, and a
            // stream carries on from its frames.
            restartStreams();
            installPreviewCallback();
            // The view only waits on the first try, so a camera that opens on a later one, or in
            // place of one swapped out while it was being tried again, is announced from here.
            onCameraReady();
            takeHeldCaptures();
        } catch (IOException | RuntimeException e) {
            // A camera opened but never started is worse than no camera: close() would release
            // it, but takePicture() and startRecording() would both act on one configured by
            // halves. Put the module back where a failed Camera.open leaves it. RuntimeException
            // is caught with it because setParameters and startPreview throw that, not IOException,
            // on a camera that will not take what it was given.
            Log.e(TAG, "Failed to properly initialize camera", e);
            try {
                mCamera.release();
            } catch (RuntimeException released) {
                Log.w(TAG, "Camera would not release after a failed open", released);
            }
            mCamera = null;
            stopCarriedRecording();
            stopFrameEffect();
            mPreviewSize = null;
            clearPreviewBufferSize(this);
            OpenCameras.release(mHolder);
            failHeldCaptures("The camera did not open again");
            onCameraError(e);
        }
    }

    /**
     * Whether a failed open may be a camera another client has for now, rather than one this app
     * will not be given.
     *
     * <p>The old API reports every refusal the same way, as a failure to connect to the camera
     * service, so the causes that will not pass are ruled out instead: a camera that does not
     * exist, a permission not granted, and cameras turned off by device policy.</p>
     */
    private boolean mightBeBusy(int cameraId) {
        if (cameraId < 0 || cameraId >= Camera.getNumberOfCameras()) {
            return false;
        }
        if (!PermissionChecker.hasPermissions(getContext(), Manifest.permission.CAMERA)) {
            return false;
        }
        DevicePolicyManager policy =
                (DevicePolicyManager) getContext().getSystemService(Context.DEVICE_POLICY_SERVICE);
        return policy == null || !policy.getCameraDisabled(null);
    }

    /**
     * Ready once open() has a camera previewing, and not after an open that failed: the view
     * announces a ready camera as open, and an app enables its shutter on that.
     */
    @Override
    public boolean isCameraReady() {
        return mCamera != null;
    }

    /** A picture to be encoded as HEIF is taken at the highest JPEG quality, so it is set anew. */
    @Override
    public void setPictureFormat(CameraView.PictureFormat format) {
        super.setPictureFormat(format);
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            if (parameters.getJpegQuality() != stillJpegQuality()) {
                parameters.setJpegQuality(stillJpegQuality());
                mCamera.setParameters(parameters);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not change its JPEG quality", e);
        }
    }

    /** The sizes the open camera records at, or null where it won't say. */
    @Nullable
    private List<Point> listedVideoSizes() {
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            List<Camera.Size> listed = parameters.getSupportedVideoSizes();
            if (listed == null) {
                // The camera records at its preview sizes.
                listed = parameters.getSupportedPreviewSizes();
            }
            return listed == null ? null : toPoints(listed);
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not say what sizes it records at", e);
            return null;
        }
    }

    /**
     * The sizes the open camera lists for recording, or null where it lists none and records at
     * its preview's size.
     */
    @MainThread
    @Nullable
    private List<Point> ownVideoSizes() {
        try {
            List<Camera.Size> listed = mCamera.getParameters().getSupportedVideoSizes();
            return listed == null ? null : toPoints(listed);
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not say what sizes it records at", e);
            return null;
        }
    }

    /**
     * The size to record at for a ratio asked for: the largest of the camera's sizes of that
     * shape that fits within the profile's, which is what its encoder was set up for. Without a
     * ratio, the view's shape where that is matched, as {@link #viewShapedVideoSize} picks it.
     * Null where neither is asked for, or none fits, and the profile's size stands.
     */
    @VisibleForTesting
    @Nullable
    Point shapedVideoSize(@NonNull List<Point> sizes, int profileWidth, int profileHeight) {
        float ratio = outputRatio();
        if (ratio <= 0) {
            return matchesViewShape()
                    ? viewShapedVideoSize(sizes, profileWidth, profileHeight) : null;
        }
        int longSide = Math.max(profileWidth, profileHeight);
        int shortSide = Math.min(profileWidth, profileHeight);
        Point best = null;
        for (Point size : sizes) {
            int sizeLong = Math.max(size.x, size.y);
            int sizeShort = Math.min(size.x, size.y);
            if (sizeLong > longSide || sizeShort > shortSide
                    || Math.abs((float) sizeLong / sizeShort - ratio) >= 0.01f) {
                continue;
            }
            if (best == null || area(size) > area(best)) {
                best = size;
            }
        }
        return best;
    }

    /**
     * The size to record at for the view's shape. The camera feeds the recorder itself, so
     * nothing cuts its frames to the view as the other backends do, and the camera has to write
     * that shape: the largest size it lists in the shape the camera sees the view in, at the
     * quality's resolution, and within the camera's largest profile, which its encoder takes. The
     * quality's resolution is no more lines than its profile and more than the next standard
     * height down, so a 4K recording never drops to 1080 lines for its shape, nor a 720p one to
     * 480. Null where the profile's size has that shape already, or the camera lists no such
     * size, and the profile's size stands.
     */
    @VisibleForTesting
    @MainThread
    @Nullable
    Point viewShapedVideoSize(@NonNull List<Point> sizes, int profileWidth, int profileHeight) {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0 || profileWidth <= 0 || profileHeight <= 0) {
            return null;
        }
        if (getRelativeCameraOrientation(false /* isPreview */) % 180 != 0) {
            // A quarter turn, so the camera sees the view lying on its side.
            int upright = width;
            width = height;
            height = upright;
        }
        float shape = (float) width / height;
        // Within 0.01, as a ratio asked for is matched.
        if (Math.abs((float) profileWidth / profileHeight - shape) < 0.01f) {
            return null;
        }
        int lines = Math.min(profileWidth, profileHeight);
        int longest = Math.max(profileWidth, profileHeight);
        int fewerLines = 0;
        for (int standard : STANDARD_LINES) {
            if (standard < lines) {
                fewerLines = standard;
                break;
            }
        }
        int camera = getActiveCamera();
        if (camera != INVALID_CAMERA_ID
                && CamcorderProfile.hasProfile(camera, CamcorderProfile.QUALITY_HIGH)) {
            CamcorderProfile high = CamcorderProfile.get(camera, CamcorderProfile.QUALITY_HIGH);
            longest = Math.max(longest, Math.max(high.videoFrameWidth, high.videoFrameHeight));
        }
        Point best = null;
        for (Point size : sizes) {
            int sizeLines = Math.min(size.x, size.y);
            if (size.y <= 0 || Math.abs((float) size.x / size.y - shape) >= 0.01f
                    || sizeLines > lines || sizeLines <= fewerLines
                    || Math.max(size.x, size.y) > longest) {
                continue;
            }
            if (best == null || area(size) > area(best)) {
                best = size;
            }
        }
        return best;
    }

    @Override
    public void setAspectRatio(@NonNull CameraView.AspectRatio aspectRatio) {
        super.setAspectRatio(aspectRatio);
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            applyPictureSize(parameters);
            mCamera.setParameters(parameters);
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not change its picture size", e);
        }
        // The recording's size, and so whether it is drawn, follows this.
        onMainThread(this::applyFrameEffect);
    }

    @Override
    public void setQuality(CameraView.Quality quality) {
        super.setQuality(quality);
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            applyPictureSize(parameters);
            mCamera.setParameters(parameters);
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not change its picture size", e);
        }
        // The recording's size, and so whether it is drawn, follows this.
        onMainThread(this::applyFrameEffect);
    }

    /** Moves an open camera's frames into or out of GL where that changes what a recording needs. */
    @Override
    public void setMatchPreviewAspectRatio(boolean enabled) {
        super.setMatchPreviewAspectRatio(enabled);
        onMainThread(this::applyFrameEffect);
    }

    /** Asks for the picture size the quality allows. */
    private void applyPictureSize(Camera.Parameters parameters) {
        List<Point> sizes = toPoints(parameters.getSupportedPictureSizes());
        float ratio = outputRatio();
        Point size = ratio > 0
                ? choosePictureSize(sizes, getQuality(), new Point(Math.round(ratio * 1000), 1000),
                        true /* matchPreview */, true /* strict */)
                : choosePictureSize(sizes, getQuality(), mPreviewSize == null ? null
                                : new Point(mPreviewSize.width, mPreviewSize.height),
                        matchesViewShape());
        if (size != null) {
            parameters.setPictureSize(size.x, size.y);
        }
    }

    /**
     * The picture size a quality takes, by the rule Camera2 picks its still size with: the
     * largest size the camera lists within the quality's bound - 1080p for HIGH, 720p for MEDIUM,
     * 480p for LOW and none for MAX - and the preview's shape where that costs no more than half
     * the pixels. A quality with nothing within its bound takes what the next one up would.
     *
     * @param preview the preview's size, or null to match no shape
     * @return the size, or null when the camera lists none
     */
    @VisibleForTesting
    @Nullable
    static Point choosePictureSize(@NonNull List<Point> sizes, @NonNull CameraView.Quality quality,
            @Nullable Point preview, boolean matchPreview) {
        return choosePictureSize(sizes, quality, preview, matchPreview, false /* strict */);
    }

    /**
     * As {@link #choosePictureSize(List, CameraView.Quality, Point, boolean)}, keeping to the
     * shape whatever it costs where {@code strict}, as a ratio asked for is.
     */
    @VisibleForTesting
    @Nullable
    static Point choosePictureSize(@NonNull List<Point> sizes, @NonNull CameraView.Quality quality,
            @Nullable Point preview, boolean matchPreview, boolean strict) {
        if (sizes.isEmpty()) {
            return null;
        }
        // From the quality asked for up to MAX, which takes anything.
        CameraView.Quality[] qualities = {CameraView.Quality.LOW, CameraView.Quality.MEDIUM,
                CameraView.Quality.HIGH, CameraView.Quality.MAX};
        int first = 0;
        while (qualities[first] != quality) {
            first++;
        }
        for (int i = first; i < qualities.length; i++) {
            List<Point> within = within(sizes, qualities[i]);
            if (within.isEmpty()) {
                continue;
            }
            Point largest = Collections.max(within, BY_AREA);
            if (!matchPreview || preview == null) {
                return largest;
            }
            List<Point> matching = new ArrayList<>();
            for (Point size : within) {
                if (Math.abs((float) size.x / size.y - (float) preview.x / preview.y) < 0.01f) {
                    matching.add(size);
                }
            }
            if (matching.isEmpty()) {
                return largest;
            }
            Point largestMatching = Collections.max(matching, BY_AREA);
            return !strict && area(largestMatching) < area(largest) * MIN_MATCHED_PIXEL_FRACTION
                    ? largest : largestMatching;
        }
        return Collections.max(sizes, BY_AREA);
    }

    /** The sizes no larger, either way, than a quality's bound. MAX has none. */
    @NonNull
    private static List<Point> within(@NonNull List<Point> sizes,
            @NonNull CameraView.Quality quality) {
        Point bound;
        switch (quality) {
            case LOW:
                bound = new Point(640, 480);
                break;
            case MEDIUM:
                bound = new Point(1280, 720);
                break;
            case HIGH:
                bound = new Point(1920, 1080);
                break;
            case MAX:
            default:
                return sizes;
        }
        List<Point> within = new ArrayList<>();
        for (Point size : sizes) {
            if (size.x <= bound.x && size.y <= bound.y) {
                within.add(size);
            }
        }
        return within;
    }

    @NonNull
    private static List<Point> toPoints(@Nullable List<Camera.Size> sizes) {
        List<Point> points = new ArrayList<>();
        if (sizes != null) {
            for (Camera.Size size : sizes) {
                points.add(new Point(size.width, size.height));
            }
        }
        return points;
    }

    private static long area(@NonNull Point size) {
        return (long) size.x * size.y;
    }

    /**
     * Lights the flash as the torch asks, or as the strategy does, in a camera's parameters. A
     * camera with no flash unit lists no flash modes, and is left alone. While a photo mode is
     * on, neither lights it.
     */
    private void applyFlash(@NonNull Camera.Parameters parameters) {
        boolean photoMode = isPhotoModeOn();
        String mode = flashMode(parameters.getSupportedFlashModes(),
                photoMode ? CameraView.Flash.OFF : getFlash(), isTorchEnabled() && !photoMode);
        if (mode != null) {
            parameters.setFlashMode(mode);
        }
    }

    /**
     * Keeps the preview as quick as on the other backends. Left alone, the camera service gives
     * the old API the widest range a camera lists, which can let a dim scene run at 5 fps; the
     * metering before a flash picture counts frames, so it then takes three times as long.
     *
     * <p>Set apart from the other parameters, so a camera that will not take the range it lists
     * keeps its own and still opens.</p>
     */
    @MainThread
    private static void applyPreviewFpsRange(@NonNull Camera camera) {
        try {
            Camera.Parameters parameters = camera.getParameters();
            int[] range = previewFpsRange(parameters.getSupportedPreviewFpsRange());
            if (range == null) {
                return;
            }
            parameters.setPreviewFpsRange(range[Camera.Parameters.PREVIEW_FPS_MIN_INDEX],
                    range[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]);
            camera.setParameters(parameters);
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not take a preview frame rate range", e);
        }
    }

    /**
     * The preview frame rate range to use: the fastest top rate up to {@link #MAX_PREVIEW_FPS},
     * and with it the lowest floor of at least {@link #MIN_PREVIEW_FPS}, so a dim scene gets the
     * longest exposures that still keep the preview smooth. A camera whose every range is faster
     * gets its slowest, and one whose every floor is lower gets its highest floor.
     *
     * @return the range, or null for a camera that lists none
     */
    @AnyThread
    @VisibleForTesting
    @Nullable
    static int[] previewFpsRange(@Nullable List<int[]> supported) {
        if (supported == null) {
            return null;
        }
        int[] best = null;
        for (int[] range : supported) {
            if (range != null && range.length > Camera.Parameters.PREVIEW_FPS_MAX_INDEX
                    && (best == null || isBetterPreviewFpsRange(range, best))) {
                best = range;
            }
        }
        return best;
    }

    /**
     * The maximum duration, in milliseconds of video, at which this module ends a recording drawn
     * through GL itself rather than telling the recorder, or 0 to tell the recorder.
     *
     * <p>Android 8 to 11, as Camera2 does. There, a surface recording that reaches its limit can
     * crash mediaserver: the recorder stops its encoder, and the stop() that has to follow to
     * finish the file hands that encoder a stop time, dereferencing it if it has already drained
     * and been released. The file is left without its movie header. A recording the camera writes
     * into the recorder itself has no surface, and keeps the recorder's limit.</p>
     *
     * @param maxDurationMillis the recording's maximum duration, 0 or less for none
     */
    @VisibleForTesting
    static long ownDurationLimitMillis(long maxDurationMillis, int sdkInt) {
        if (sdkInt < 26 || sdkInt >= 31) {
            return 0;
        }
        return Math.max(maxDurationMillis, 0);
    }

    /**
     * The capture rate a time-lapse the camera hands straight to the recorder is given: a quarter
     * of a frame quicker than one frame in every {@code speed} at the recording's frame rate.
     *
     * <p>The recorder keeps the first frame taken at least one capture interval after the last
     * frame it kept. Given exactly {@code speed} frames' time, a camera whose frames come a whole
     * number to the interval, as at 15, 24, 30 or 60 frames a second, has one land a hair short
     * of it about as often as not, and the recorder keeps the one after: at 15 frames a second, a
     * sixth frame rather than a fifth, which plays twelve times as fast for ten. The recorder also
     * takes a pause off the frames after it on the scale of the rate it was given, which then
     * puts the first frame after a pause almost on top of the last before it. The quarter frame
     * takes in timestamps that jitter, and still leaves out the frame before for a camera up to
     * twice the recording's frame rate.</p>
     */
    @AnyThread
    @VisibleForTesting
    static double timeLapseCaptureRate(int frameRate, int speed) {
        return frameRate / (speed - 0.25);
    }

    /** Whether one preview frame rate range suits {@link #previewFpsRange} better than another. */
    @AnyThread
    private static boolean isBetterPreviewFpsRange(@NonNull int[] range, @NonNull int[] than) {
        int max = range[Camera.Parameters.PREVIEW_FPS_MAX_INDEX];
        int thanMax = than[Camera.Parameters.PREVIEW_FPS_MAX_INDEX];
        if (max != thanMax) {
            boolean capped = max <= MAX_PREVIEW_FPS;
            if (capped != (thanMax <= MAX_PREVIEW_FPS)) {
                return capped;
            }
            return capped ? max > thanMax : max < thanMax;
        }
        int min = range[Camera.Parameters.PREVIEW_FPS_MIN_INDEX];
        int thanMin = than[Camera.Parameters.PREVIEW_FPS_MIN_INDEX];
        boolean floored = min >= MIN_PREVIEW_FPS;
        if (floored != (thanMin >= MIN_PREVIEW_FPS)) {
            return floored;
        }
        return floored ? min < thanMin : min > thanMin;
    }

    /**
     * The camera's preview frame rate range, or null for a camera that will not say.
     */
    @MainThread
    @Nullable
    private static int[] previewFpsRangeOf(@NonNull Camera camera) {
        try {
            int[] range = new int[2];
            camera.getParameters().getPreviewFpsRange(range);
            // A camera without a range leaves both bounds at 0.
            return range[Camera.Parameters.PREVIEW_FPS_MAX_INDEX] > 0 ? range : null;
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not give its preview frame rate range", e);
            return null;
        }
    }

    /**
     * The fixed preview frame rate range a recording holds when no rate was asked for: 30 fps,
     * or else the fastest fixed range the camera lists below it. The range MediaRecorder leaves
     * would let a dim scene slow the recording to its floor, where Camera2's record template
     * holds a fixed rate.
     *
     * @return the range, or null for a camera that lists no fixed range up to 30 fps
     */
    @AnyThread
    @VisibleForTesting
    @Nullable
    static int[] recordingFpsRange(@Nullable List<int[]> supported) {
        if (supported == null) {
            return null;
        }
        int[] best = null;
        for (int[] range : supported) {
            if (range == null || range.length <= Camera.Parameters.PREVIEW_FPS_MAX_INDEX) {
                continue;
            }
            int max = range[Camera.Parameters.PREVIEW_FPS_MAX_INDEX];
            if (range[Camera.Parameters.PREVIEW_FPS_MIN_INDEX] == max && max > 0
                    && max <= MAX_PREVIEW_FPS
                    && (best == null || max > best[Camera.Parameters.PREVIEW_FPS_MAX_INDEX])) {
                best = range;
            }
        }
        return best;
    }

    /**
     * The flash mode for a strategy and the torch: the torch when it is on and the camera has
     * one, the strategy where the camera offers it, and off otherwise.
     *
     * @return the mode, or null for a camera that lists none
     */
    @VisibleForTesting
    @Nullable
    static String flashMode(@Nullable List<String> supported, @NonNull CameraView.Flash flash,
            boolean torch) {
        if (supported == null || supported.isEmpty()) {
            return null;
        }
        if (torch && supported.contains(Camera.Parameters.FLASH_MODE_TORCH)) {
            return Camera.Parameters.FLASH_MODE_TORCH;
        }
        String wanted;
        switch (flash) {
            case ON:
                wanted = Camera.Parameters.FLASH_MODE_ON;
                break;
            case AUTO:
                wanted = Camera.Parameters.FLASH_MODE_AUTO;
                break;
            case OFF:
            default:
                wanted = Camera.Parameters.FLASH_MODE_OFF;
                break;
        }
        if (supported.contains(wanted)) {
            return wanted;
        }
        return supported.contains(Camera.Parameters.FLASH_MODE_OFF)
                ? Camera.Parameters.FLASH_MODE_OFF : null;
    }

    /** Puts the flash right on the open camera, for a strategy or a torch that changed. */
    @MainThread
    private void updateFlash() {
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            applyFlash(parameters);
            mCamera.setParameters(parameters);
        } catch (RuntimeException e) {
            // A recording holds the camera unlocked, and the camera takes no parameters then.
            Log.w(TAG, "Camera would not change its flash", e);
        }
    }

    @MainThread
    @Override
    public void setFlash(CameraView.Flash flash) {
        super.setFlash(flash);
        updateFlash();
    }

    /** A photo mode keeps the flash and the torch off, and gives them back once it is off. */
    @MainThread
    @Override
    protected void onPhotoModeChanged() {
        updateFlash();
    }

    /** Whether the open camera has a flash unit, which it says by listing a mode that lights it. */
    @Override
    public boolean hasFlash() {
        List<String> modes = flashModes();
        return modes != null && (modes.contains(Camera.Parameters.FLASH_MODE_ON)
                || modes.contains(Camera.Parameters.FLASH_MODE_TORCH));
    }

    /** The open camera's flash modes, or null when it is closed or lists none. */
    @Nullable
    private List<String> flashModes() {
        if (mCamera == null) {
            return null;
        }
        try {
            return mCamera.getParameters().getSupportedFlashModes();
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not say what its flash can do", e);
            return null;
        }
    }

    @Override
    public void close() {
        Log.d(TAG, "onClose() activeCamera="+getActiveCamera());
        mBusyRetry.cancel();
        OpenCameras.release(mHolder);
        mOnPreviewFrame = null;
        mHandler.removeCallbacks(mPreviewFrameTimeout);
        mHandler.removeCallbacks(mSettleRunnable);
        if (mBurst != null) {
            Burst burst = mBurst;
            File outstanding = mBurstFile;
            mBurstFile = null;
            if (outstanding != null) {
                burst.onPictureFailed(outstanding);
            } else {
                burst.end();
            }
        }
        // Whatever reopens the camera next, it is a camera this asked nothing of.
        failHeldCaptures("The camera closed before it was open again");
        if (isRecording() && !mCarryingRecording) {
            // The recorder holds the camera, so releasing the camera under a running recording
            // leaves an encoder writing to a file nothing will ever finish, and isRecording()
            // answering yes for a camera that no longer exists.
            stopRecording();
        }
        // A close while a picture finishes takes back the open that was waiting for it.
        mOpenAfterPicture = false;
        mOpenAfterRelease = false;
        // The next camera starts with none of the subject's areas.
        mFocusModeBeforeSubject = null;
        mSubjectFocusRunning = false;
        if (mCamera != null) {
            // Frames already queued for the preview callback are still handled after release(),
            // and for a callback set without buffers the camera re-arms it on each one, which
            // throws on a released camera. With the callback taken off first, they're dropped.
            mCamera.setPreviewCallback(null);
            // Faces seen until the camera is released are not this view's any more.
            mCamera.setFaceDetectionListener(null);
            if (mTakingPicture && mPictureExposed) {
                // Released, the camera would never deliver the picture its shutter has fired
                // for, so it is kept until it does. Its preview has stopped for the picture.
                mClosingCamera = mCamera;
                mCamera = null;
                stopFrameEffect();
                mPreviewSize = null;
                mPreviewSizeBeforeRecording = null;
                clearPreviewBufferSize(this);
                mHandler.postDelayed(mFinishPictureTimeout, FINISH_PICTURE_TIMEOUT_MILLIS);
                return;
            }
            boolean lost = mTakingPicture;
            Camera camera = mCamera;
            mCamera = null;
            // A picture the released camera never hands over lets the renderer go.
            LegacyPictureListener listener = mPictureListener;
            mPictureListener = null;
            if (listener != null) {
                listener.abandon();
            }
            // Released on a thread of its own, which the camera service takes a phone a few
            // hundred milliseconds to do; whatever opens a camera next waits for it. The renderer
            // the camera writes into is torn down there too, once the camera is released, since
            // its GL thread can take as long to let go. A recording carried on to the next camera
            // keeps it, to draw that camera's frames into the same recorder.
            LegacyCameraCloser.release(camera, mCarryingRecording ? null : stopFrameEffectLater());
            mPreviewSize = null;
            mPreviewSizeBeforeRecording = null;
            clearPreviewBufferSize(this);
            // A released camera delivers no picture still being taken, so one that had not
            // reached its shutter fails now.
            mTakingPicture = false;
            mPictureExposed = false;
            if (lost) {
                onImageFailed(new CameraError.Cancelled(
                        "The camera closed before the picture was taken"));
            }
        }
    }

    /** Releases a camera kept for a picture, and opens the one an open was waiting to. */
    @MainThread
    private void releaseClosingCamera() {
        Camera camera = mClosingCamera;
        if (camera == null) {
            return;
        }
        mClosingCamera = null;
        mHandler.removeCallbacks(mFinishPictureTimeout);
        LegacyCameraCloser.release(camera);
        if (mOpenAfterPicture) {
            mOpenAfterPicture = false;
            // Which waits for the release in turn.
            open();
        }
    }

    /**
     * Turns the preview with the device by the camera's display orientation, which was set as it
     * opened, then re-aims it as a layout pass does. The old API takes a new display orientation
     * while it previews, so the camera stays open.
     */
    @MainThread
    @Override
    public void onDeviceTurned() {
        Camera camera = mCamera;
        if (camera != null) {
            try {
                camera.setDisplayOrientation(getRelativeCameraOrientation());
            } catch (RuntimeException e) {
                Log.w(TAG, "The camera would not turn its preview with the device", e);
            }
        }
        onLayoutChanged();
    }

    @Override
    public void onLayoutChanged() {
        if (mPreviewSize == null) {
            return;
        }

        int cameraOrientation = getRelativeCameraOrientation();
        transformPreview(getWidth(), getHeight(), getPreviewWidth(), getPreviewHeight(), cameraOrientation);
        if (Build.VERSION.SDK_INT >= 21 && mEffect != null) {
            // Which way round a renderer's drawing goes turns with the preview.
            mEffect.setShownOrientation(shownRotation(cameraOrientation),
                    isUsingFrontFacingCamera());
        }
    }

    private void transformPreview(int viewWidth, int viewHeight, int previewWidth, int previewHeight, int cameraOrientation) {
        if (DEBUG) {
            Log.d(TAG, String.format("Configuring SurfaceView matrix: "
                            + "viewWidth=%s, viewHeight=%s, previewWidth=%s, previewHeight=%s, cameraOrientation=%s",
                    viewWidth, viewHeight, previewWidth, previewHeight, cameraOrientation));
        }

        Matrix matrix = new Matrix();

        // Because the camera already rotates the preview for us (@see Camera.setDisplayOrientation(int)},
        // we need to flip the width/height to the dimensions we'll actually be given.
        if (cameraOrientation == 90 || cameraOrientation == 270) {
            int temp = previewWidth;
            previewWidth = previewHeight;
            previewHeight = temp;
        }

        // We want to maintain aspect ratio, but we also want both sides to be >= the view's width and height.
        // Otherwise, there will be blank space around our preview.
        double aspectRatio = (double) previewHeight / (double) previewWidth;
        int newWidth, newHeight;
        if (getHeight() > viewWidth * aspectRatio) {
            newWidth = (int) (viewHeight / aspectRatio);
            newHeight = viewHeight;
        } else {
            newWidth = viewWidth;
            newHeight = (int) (viewWidth * aspectRatio);
        }

        // We scale the image up so that it definitely fits (or overflows) our bounds
        matrix.setScale((float) newWidth / (float) viewWidth, (float) newHeight / (float) viewHeight);

        // And then we reposition it so that it's centered
        matrix.postTranslate((viewWidth - newWidth) / 2f, (viewHeight - newHeight) / 2f);

        // And once we're done, we apply our changes.
        setTransform(matrix);
    }

    /** The platform plays the old API's click and recording tones itself. */
    @Override
    protected boolean playsSystemSounds() {
        return true;
    }

    @Override
    protected boolean playsOwnClick() {
        return mPlaysOwnClick;
    }

    @Override
    public void setShutterSoundEnabled(boolean enabled) {
        super.setShutterSoundEnabled(enabled);
        applyShutterSound();
    }

    @Override
    public void setShutterSound(int soundRes) {
        super.setShutterSound(soundRes);
        applyShutterSound();
    }

    /**
     * Asks the platform to play its click or not, silencing it for the app's own sound. Where a
     * shutter sound is required it refuses, and its click plays instead of the app's. The
     * recording tones it plays regardless.
     */
    private void applyShutterSound() {
        if (mCamera == null) {
            mPlaysOwnClick = false;
            mBurstClicks = false;
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) {
            // The click cannot be silenced before API 17, so it plays in place of the app's own.
            mPlaysOwnClick = false;
            mBurstClicks = mBurst != null;
            return;
        }
        boolean custom = getShutterSound() != 0;
        try {
            // A burst plays its own sound in place of the click, where the click can be silenced.
            boolean applied = mCamera.enableShutterSound(
                    mBurst == null && isShutterSoundEnabled() && !custom);
            mPlaysOwnClick = custom && applied;
            mBurstClicks = mBurst != null && !applied;
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to set the shutter sound", e);
            mPlaysOwnClick = false;
            mBurstClicks = mBurst != null;
        }
    }

    @Override
    protected boolean platformClicksBurstPictures() {
        return mBurstClicks;
    }

    @Override
    public void takePicture(File file) {
        if (mCamera == null && isReopening()) {
            mHeldCaptures.add(new HeldCapture(false, () -> takePicture(file)));
            return;
        }
        if (mCamera == null) {
            // Nothing is holding a caller to the camera's lifecycle - a button is pressed when it
            // is pressed - so this is a state an app reaches rather than a programming error, and
            // the answer is the failure callback it is already listening to.
            Log.w(TAG, "Cannot take a picture before the camera is open");
            onImageFailed(notOpenError("The camera is not open"));
            return;
        }
        if (mBurst != null) {
            Log.w(TAG, "Cannot take a picture while a burst is running");
            onImageFailed(new CameraError.Cancelled("A burst is running"));
            return;
        }
        if (mTakingPicture) {
            Log.w(TAG, "Ignoring a picture asked for while another is being taken");
            onImageFailed(new CameraError.Cancelled("Another picture is being taken"));
            return;
        }
        boolean recording = isRecording();
        if (recording && mRecordingThroughGl && Build.VERSION.SDK_INT >= 21 && mEffect != null) {
            takeDrawnPicture(mEffect, file);
            return;
        }
        if (recording && !mVideoSnapshotSupported) {
            Log.w(TAG, "This camera cannot take a picture while it records");
            onImageFailed(new CameraError.UnsupportedFeature(
                    "This camera cannot take a picture while it records"));
            return;
        }
        LegacyPictureListener listener = new LegacyPictureListener(
                file, getRelativeCameraOrientation(false /* isPreview */),
                isUsingFrontFacingCamera(), exifCaptureParameters(), this);
        mPictureListener = listener;
        // During a recording the camera keeps its preview running for the recorder, so the
        // picture neither stops it nor needs it started again, and never fires the flash, which
        // the recording would show.
        String flashMode = null;
        if (recording) {
            listener.keepPreview();
            flashMode = turnFlashOff(mCamera);
        }
        String restoredFlashMode = flashMode;
        mTakingPicture = true;
        mPictureExposed = false;
        // A camera closed before its shutter fires is released on a thread of its own, and may
        // still fire it and deliver the picture meanwhile; that picture has already failed.
        Camera taking = mCamera;
        try {
            mCamera.takePicture(() -> {
                if (taking != mCamera) {
                    return;
                }
                // Before onShutter, because an app may close the camera from inside it, and the
                // close has to see the picture it is to wait for.
                mPictureExposed = true;
                onShutter();
            }, null, (data, camera) -> {
                if (camera != mCamera && camera != mClosingCamera) {
                    return;
                }
                mTakingPicture = false;
                mPictureExposed = false;
                listener.onPictureTaken(data, camera);
                if (restoredFlashMode != null && camera == mCamera) {
                    setFlashMode(camera, restoredFlashMode);
                }
                if (camera == mClosingCamera) {
                    releaseClosingCamera();
                }
            });
        } catch (RuntimeException e) {
            // Thrown rather than reported, as for a picture asked for while the preview is
            // stopped.
            mTakingPicture = false;
            if (restoredFlashMode != null) {
                setFlashMode(mCamera, restoredFlashMode);
            }
            listener.abandon();
            Log.w(TAG, "The camera refused to take a picture", e);
            onImageFailed(CameraErrors.fromThrowable("The camera refused to take a picture", e));
        }
    }

    /**
     * Takes a picture during a recording drawn through GL from the next frame drawn, as the
     * recording holds it: upright and mirrored as the preview shows it, at the preview's size, and
     * cut to the view's shape where pictures take it.
     */
    @RequiresApi(21)
    @MainThread
    private void takeDrawnPicture(@NonNull LegacyEffect effect, @NonNull File file) {
        int orientation = getRelativeCameraOrientation(false /* isPreview */);
        Size buffer = new Size(getPreviewWidth(), getPreviewHeight());
        mTakingPicture = true;
        new DrawnPicture(this, mCamera, effect, file, buffer,
                drawnPictureSize(buffer, orientation), orientation, isUsingFrontFacingCamera(),
                exifCaptureParameters()).executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    /**
     * The size of a picture drawn from a preview frame of this size: the frame upright, cut to the
     * view's shape where pictures take it.
     */
    @RequiresApi(21)
    @MainThread
    @NonNull
    private Size drawnPictureSize(@NonNull Size buffer, int rotationDegrees) {
        boolean quarterTurned = rotationDegrees % 180 != 0;
        int width = quarterTurned ? buffer.getHeight() : buffer.getWidth();
        int height = quarterTurned ? buffer.getWidth() : buffer.getHeight();
        if (matchesViewShape() && getWidth() > 0 && getHeight() > 0) {
            float view = (float) getWidth() / getHeight();
            if ((float) width / height > view) {
                width = Math.round(height * view);
            } else {
                height = Math.round(width / view);
            }
        }
        return new Size(Math.max(1, width), Math.max(1, height));
    }

    /** A picture drawn from the next frame of a recording drawn through GL, on its way to disk. */
    @RequiresApi(21)
    private static final class DrawnPicture extends AsyncTask<Void, Void, IOException> {
        /** The module the picture is reported to. */
        private final LegacyCameraModule mModule;
        /** The camera the picture is taken from, so a later one is not told of it. */
        @Nullable private final Camera mCamera;
        /** The renderer drawing the recording, held running until the picture is drawn. */
        private final LegacyEffect mEffect;
        /** Where the JPEG goes. */
        private final File mFile;
        /** The camera's preview size, in the sensor's orientation. */
        private final Size mBuffer;
        /** The picture's size, upright. */
        private final Size mPicture;
        /** How far the frame is turned clockwise to be shown. */
        private final int mRotationDegrees;
        /** Whether the preview shows the frame mirrored. */
        private final boolean mMirrored;
        /** How the picture was taken, for its Exif. */
        private final ExifCaptureParameters mExifParameters;
        /** The application, whose name and version the picture records as its software. */
        private final Context mContext;
        /** Where the picture was taken, or null to leave it untagged. */
        @Nullable private final Location mLocation;
        /** The JPEG quality, from 0 to 100. */
        private final int mQuality;

        @MainThread
        DrawnPicture(@NonNull LegacyCameraModule module, @Nullable Camera camera,
                @NonNull LegacyEffect effect, @NonNull File file, @NonNull Size buffer,
                @NonNull Size picture, int rotationDegrees, boolean mirrored,
                @NonNull ExifCaptureParameters exifParameters) {
            mModule = module;
            mCamera = camera;
            mEffect = effect;
            mFile = file;
            mBuffer = buffer;
            mPicture = picture;
            mRotationDegrees = rotationDegrees;
            mMirrored = mirrored;
            mExifParameters = exifParameters;
            mContext = module.getContext().getApplicationContext();
            mLocation = module.getLocation();
            mQuality = module.getPictureQuality();
            effect.holdForPicture();
        }

        /** @return why the picture was not written, or null once it is */
        @WorkerThread
        @Override
        protected IOException doInBackground(Void... params) {
            try {
                Bitmap drawn = mEffect.drawNextFrame(mBuffer, mPicture, mRotationDegrees,
                        mMirrored, this::publishProgress);
                return DrawnPictures.write(mContext, drawn, mFile, mQuality, mExifParameters,
                        mLocation) ? null : new IOException("Failed to write the drawn picture");
            } catch (IOException e) {
                return e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new IOException("Interrupted while drawing the picture", e);
            } finally {
                mEffect.releasePicture();
            }
        }

        /** The frame is drawn: the picture's shutter. */
        @MainThread
        @Override
        protected void onProgressUpdate(Void... values) {
            if (mModule.mCamera == mCamera) {
                mModule.onShutter();
            }
        }

        @MainThread
        @Override
        protected void onPostExecute(@Nullable IOException error) {
            if (mModule.mCamera == mCamera) {
                mModule.mTakingPicture = false;
            }
            if (error == null) {
                mModule.showImageConfirmation(mFile);
            } else {
                Log.e(TAG, "Failed to draw a picture during the recording", error);
                mModule.onImageFailed(CameraErrors.writeFailed(
                        "Could not draw the picture", mFile, error));
            }
        }
    }

    /**
     * The Exif a picture taken now should carry about how it was taken, read from the camera's
     * parameters before the capture can change them.
     */
    @NonNull
    private ExifCaptureParameters exifCaptureParameters() {
        ExifCaptureParameters parameters;
        try {
            parameters = ExifCaptureParameters.forLegacyCamera(mCamera.getParameters());
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to read the camera's parameters for a picture's Exif", error);
            parameters = new ExifCaptureParameters();
        }
        // The camera's own scene, unless a photo mode names one.
        int photoMode = getPhotoModeInUse();
        return photoMode == CameraView.PhotoMode.NONE ? parameters
                : parameters.setPhotoMode(photoMode);
    }

    /**
     * Takes a burst one picture at a time, since the camera stops its preview for each and has to
     * be restarted before the next. The next is asked for as soon as the preview restarts, while
     * the last is still being saved.
     */
    @Override
    protected void startBurst(@NonNull Burst burst) {
        Camera camera = mCamera;
        if (camera == null || isRecording() || mBurst != null || mTakingPicture) {
            Log.w(TAG, "Cannot take a burst in the camera's current state");
            burst.end();
            return;
        }
        mBurst = burst;
        applyShutterSound();
        String flashMode = turnFlashOff(camera);
        burst.whenFinished(() -> {
            if (mBurst != burst) {
                return;
            }
            mBurst = null;
            mBurstFile = null;
            applyShutterSound();
            if (flashMode != null) {
                setFlashMode(camera, flashMode);
            }
        });
        takeBurstPicture(burst);
    }

    private void takeBurstPicture(@NonNull Burst burst) {
        Camera camera = mCamera;
        if (mBurst != burst) {
            return;
        }
        if (camera == null) {
            burst.end();
            return;
        }
        File file = burst.nextFile();
        if (file == null) {
            return;
        }
        mBurstFile = file;
        LegacyPictureListener listener = new LegacyPictureListener(
                file, getRelativeCameraOrientation(false /* isPreview */),
                isUsingFrontFacingCamera(), exifCaptureParameters(), this,
                burst.getExecutor(),
                new LegacyPictureListener.Callback() {
                    @Override
                    public void onPreviewRestarted(boolean restarted) {
                        mBurstFile = null;
                        if (!restarted) {
                            burst.end();
                            return;
                        }
                        awaitPreviewFrame(() -> takeBurstPicture(burst));
                    }

                    @Override
                    public void onPictureSaved(@NonNull File saved) {
                        burst.onPictureTaken(saved);
                    }

                    @Override
                    public void onPictureFailed(@NonNull File failed,
                            @Nullable Throwable cause) {
                        burst.onPictureFailed(failed);
                    }
                });
        mPictureListener = listener;
        try {
            // The shutter callback plays nothing: the burst's sound starts with the first
            // picture, and the platform clicks for each only where it cannot be silenced. It is
            // all this API says of when the picture was exposed.
            camera.takePicture(() -> {
                // A camera closed mid-burst may still fire while it is released; the burst ended.
                if (camera != mCamera) {
                    return;
                }
                onPictureShutter(file);
                onBurstShutter();
            }, null, whileOpen(listener));
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to take a burst picture", e);
            listener.abandon();
            mBurstFile = null;
            burst.onPictureFailed(file);
        }
    }

    /**
     * Hands on only the pictures of the camera open now. A camera closed since may still deliver
     * one while it is released on a thread of its own, after its picture has been failed.
     */
    @NonNull
    private Camera.PictureCallback whileOpen(@NonNull Camera.PictureCallback callback) {
        return (data, camera) -> {
            if (camera == mCamera) {
                callback.onPictureTaken(data, camera);
            }
        };
    }

    /**
     * Runs an action once the restarted preview shows a frame, or after
     * {@link #PREVIEW_FRAME_TIMEOUT_MILLIS} if none is shown. A camera asked for a picture before
     * its preview is running again can fail the request and stay broken until it is reopened, as
     * the API 15 emulator's does; a frame on screen says the preview is running.
     */
    @MainThread
    private void awaitPreviewFrame(@NonNull Runnable action) {
        mOnPreviewFrame = action;
        mHandler.removeCallbacks(mPreviewFrameTimeout);
        mHandler.postDelayed(mPreviewFrameTimeout, PREVIEW_FRAME_TIMEOUT_MILLIS);
    }

    @MainThread
    @Override
    public void onPreviewFrameShown() {
        SurfaceTexture texture = getSurfaceTexture();
        if (texture != null) {
            // The camera draws straight into the preview, and its frames are the recording's.
            onCameraFrameShown(texture.getTimestamp());
        }
        Runnable action = mOnPreviewFrame;
        if (action == null) {
            return;
        }
        mOnPreviewFrame = null;
        mHandler.removeCallbacks(mPreviewFrameTimeout);
        action.run();
    }

    /**
     * Turns off a flash that would fire for a picture, leaving a torch alone.
     *
     * @return the mode to put back afterwards, or null if nothing changed
     */
    @Nullable
    private static String turnFlashOff(@NonNull Camera camera) {
        try {
            Camera.Parameters parameters = camera.getParameters();
            String mode = parameters.getFlashMode();
            List<String> modes = parameters.getSupportedFlashModes();
            boolean fires = Camera.Parameters.FLASH_MODE_ON.equals(mode)
                    || Camera.Parameters.FLASH_MODE_AUTO.equals(mode)
                    || Camera.Parameters.FLASH_MODE_RED_EYE.equals(mode);
            if (!fires || modes == null || !modes.contains(Camera.Parameters.FLASH_MODE_OFF)) {
                return null;
            }
            parameters.setFlashMode(Camera.Parameters.FLASH_MODE_OFF);
            camera.setParameters(parameters);
            return mode;
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to turn the flash off", e);
            return null;
        }
    }

    private static void setFlashMode(@NonNull Camera camera, @NonNull String mode) {
        try {
            Camera.Parameters parameters = camera.getParameters();
            parameters.setFlashMode(mode);
            camera.setParameters(parameters);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to put the flash back", e);
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @Override
    public void startRecording(File file) {
        if (mCamera == null && isReopening()) {
            // Made here, under this method's microphone requirement, so the later start needs no
            // other. Should the permission be gone by the time the camera is back, the recording
            // fails as one asked for without it does.
            mHeldCaptures.add(new HeldCapture(true, () -> {
                if (ContextCompat.checkSelfPermission(getContext(),
                        Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    onVideoFailed(new CameraError.PermissionDenied(
                            Manifest.permission.RECORD_AUDIO));
                    return;
                }
                startRecording(file);
            }));
            return;
        }
        if (mCamera == null) {
            Log.w(TAG, "Cannot record before the camera is open");
            onVideoFailed(notOpenError("The camera is not open"));
            return;
        }
        if (Build.VERSION.SDK_INT < 16) {
            // Before API 16, MediaRecorder sets the camera's preview to a surface of its own, and
            // it cannot take one made from our SurfaceTexture: the camera loses its preview and
            // mediaserver aborts the recording.
            Log.w(TAG, "Recording needs API 16");
            onVideoFailed(new CameraError.UnsupportedFeature("Recording needs API 16"));
            return;
        }
        if (getSlowMotionFrameRate() > 0) {
            // This API has no high-speed session and cannot say which sizes a camera runs fast
            // at, so it offers no slow-motion frame rates and records none.
            Log.w(TAG, "The old camera API cannot record slow motion");
            onVideoFailed(new CameraError.UnsupportedFeature(
                    "The old camera API cannot record slow motion"));
            return;
        }
        // Before the recorder is set up, which leaves out sound recorded apart.
        boolean sound = !prepareRecordingSound(file) && recordsSound();
        mVideoFile = file;
        mVideoRecorder = new MediaRecorder();
        mRecordingPaused = false;

        int timeLapseSpeed = getTimeLapseSpeed();
        // Read while the camera is still the app's: from unlock() until the recorder starts, the
        // camera service refuses its parameters. A time-lapse keeps its profile's frame rate,
        // which its capture rate is worked out from.
        int frameRate = timeLapseSpeed == 1 ? steadyFrameRate() : 0;
        mFpsRangeBeforeRecording = previewFpsRangeOf(mCamera);
        List<Point> videoSizes = recordingSizes();
        CamcorderProfile profile = chooseProfile();
        Point shapedVideoSize = videoSizes == null ? null
                : shapedVideoSize(videoSizes, profile.videoFrameWidth, profile.videoFrameHeight);
        // Through GL the camera keeps writing into the renderer, which draws into the recorder's
        // surface, so the camera stays this process's.
        boolean throughGl = Build.VERSION.SDK_INT >= 21 && mEffect != null;
        mRecordingThroughGl = throughGl;
        mRecordingTimeLapse = null;
        mOwnDurationLimitMillis = throughGl
                ? ownDurationLimitMillis(getMaxVideoDuration(), Build.VERSION.SDK_INT) : 0;
        if (!throughGl) {
            previewAtRecordingSize(shapedVideoSize != null ? shapedVideoSize
                    : new Point(profile.videoFrameWidth, profile.videoFrameHeight));
            mCamera.unlock();
            mVideoRecorder.setCamera(mCamera);
        }

        // A time-lapse has no sound, since sound sped up that far is noise.
        sound &= timeLapseSpeed == 1;
        if (sound) {
            // CAMCORDER rather than MIC: on a phone with several microphones it selects the
            // one facing the same way as the camera, and it applies the camcorder tuning
            // instead of the voice-call tuning. The voice tuning is automatic gain control and
            // noise suppression built for speech, which audibly pumps on music and on room
            // ambience - exactly the material a camera records.
            try {
                mVideoRecorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            } catch (RuntimeException e) {
                // Thrown without the microphone permission.
                Log.e(TAG, "The recorder refused the microphone", e);
                abandonRecorder();
                onVideoFailed(recordingError("The recorder refused the microphone", file, e));
                return;
            }
            if (Build.VERSION.SDK_INT >= 28) {
                Inputs.choose(mVideoRecorder, this);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                MicrophoneDirections.choose(mVideoRecorder, getMicrophoneDirection());
            }
        }
        mVideoRecorder.setVideoSource(throughGl
                ? MediaRecorder.VideoSource.SURFACE : MediaRecorder.VideoSource.DEFAULT);
        CameraView.VideoCodec codec = videoCodec();
        int encoder = codec == CameraView.VideoCodec.AUTO
                ? profile.videoCodec : VideoFormats.mediaRecorderEncoder(codec);
        if (timeLapseSpeed > 1 && throughGl) {
            // The renderer keeps one frame in every timeLapseSpeed and stamps them a frame
            // apart, so the recorder writes every frame it is given. Told a capture rate, a
            // recorder fed through its surface keeps them all, a few milliseconds apart.
            TimeLapse.setUpRecorder(mVideoRecorder, profile, 1, encoder);
            mRecordingTimeLapse = new TimeLapse(timeLapseSpeed, profile.videoFrameRate,
                    mOwnDurationLimitMillis);
        } else if (timeLapseSpeed > 1) {
            // The camera hands its frames straight to the recorder, which keeps one in every
            // timeLapseSpeed of them itself.
            TimeLapse.setUpRecorder(mVideoRecorder, profile, 1, encoder);
            mVideoRecorder.setCaptureRate(
                    timeLapseCaptureRate(profile.videoFrameRate, timeLapseSpeed));
        } else if (codec != CameraView.VideoCodec.AUTO || frameRate > 0 || !sound) {
            // setProfile sets the sound up too, which MediaRecorder refuses without a source, and
            // allows no other encoder or frame rate after it.
            VideoFormats.setProfile(mVideoRecorder, profile, encoder, frameRate, sound);
        } else {
            mVideoRecorder.setProfile(profile);
        }
        int bitRate = VideoFormats.clampBitRate(codec, getVideoBitRate());
        if (bitRate > 0) {
            mVideoRecorder.setVideoEncodingBitRate(bitRate);
        } else if (frameRate > 0 && profile.videoFrameRate > 0) {
            // The profile's rate is for its own frame rate; a faster one needs more.
            mVideoRecorder.setVideoEncodingBitRate((int) Math.min(Integer.MAX_VALUE,
                    (long) profile.videoBitRate * frameRate / profile.videoFrameRate));
        }
        if (throughGl) {
            // Drawn, a recording takes any size, so one the camera would make in another shape
            // than the view's is cut to the view's, as the preview is.
            Point cut = viewShapedRecording(shapedVideoSize != null ? shapedVideoSize
                    : new Point(profile.videoFrameWidth, profile.videoFrameHeight));
            if (cut != null) {
                shapedVideoSize = cut;
            }
        }
        if (shapedVideoSize != null) {
            mVideoRecorder.setVideoSize(shapedVideoSize.x, shapedVideoSize.y);
        }
        mVideoRecorder.setOutputFile(file.getAbsolutePath());
        if (mOwnDurationLimitMillis == 0) {
            mVideoRecorder.setMaxDuration((int) getMaxVideoDuration());
        }
        mVideoRecorder.setMaxFileSize(getMaxVideoSize());
        mVideoRecorder.setOrientationHint(getRelativeCameraOrientation(false /* isPreview */));
        mVideoRecorder.setOnInfoListener((mr, what, extra) -> {
            switch (what) {
                case MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED:
                    Log.w(TAG, "Max duration for recording reached");
                    finishLimitedRecording();
                    break;
                case MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED:
                    Log.w(TAG, "Max filesize for recording reached");
                    finishLimitedRecording();
                    break;
            }
        });

        Location location = getLocation();
        if (location != null) {
            mVideoRecorder.setLocation((float) location.getLatitude(), (float) location.getLongitude());
        }

        try {
            mVideoRecorder.prepare();
            if (throughGl) {
                drawRecording(shapedVideoSize != null ? shapedVideoSize
                        : new Point(profile.videoFrameWidth, profile.videoFrameHeight));
            }
            // MediaRecorder takes the frames captured from when start() is called.
            onRecorderStarted();
            mVideoRecorder.start();
            if (Build.VERSION.SDK_INT >= 21 && mRecordingTimeLapse != null) {
                // Only now: the encoder drops frames stamped before it started.
                mRecordingTimeLapse.start();
            }
            if (mOwnDurationLimitMillis > 0) {
                // How long it takes to record that much video: a time-lapse's plays faster than
                // it was taken. Its renderer keeps no frame past the limit, so a late stop adds
                // none.
                mLimitRemainingMillis = mOwnDurationLimitMillis * timeLapseSpeed;
                mLimitCountedFrom = SystemClock.uptimeMillis();
                mHandler.postDelayed(mOwnDurationLimitReached, mLimitRemainingMillis);
            }
            holdFrameRate(frameRate);
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Could not start the recorder", e);
            abandonRecorder();
            onVideoFailed(recordingError("Could not start the recorder", file, e));
        }
    }

    /**
     * Moves the preview to a recording's size on a camera with no video stream of its own, where
     * the camera writes into the recorder itself: below API 21, where GL won't run, or for a back
     * camera whose recording has the view's shape. A recording drawn through GL takes the
     * preview's frames as they are, so the preview stays.
     *
     * <p>A camera that lists no video sizes records its preview frames, so MediaRecorder sets
     * the preview to the recording's size. It does that with the preview running, which the old
     * API doesn't allow, and a camera that carries on at the old size hands the encoder frames
     * of the wrong size: on the API 21 and 22 emulators the recording gets no frames or the
     * media server crashes copying one. So the preview stops while its size changes here, as
     * Camera.Parameters asks, and the recorder finds it at the size it wants. It goes back to
     * its own size when the recording stops.</p>
     */
    private void previewAtRecordingSize(@NonNull Point size) {
        Camera camera = mCamera;
        Camera.Size own = mPreviewSize;
        try {
            Camera.Parameters parameters = camera.getParameters();
            if (own == null || parameters.getSupportedVideoSizes() != null
                    || (own.width == size.x && own.height == size.y)) {
                return;
            }
            Camera.Size listed = null;
            for (Camera.Size preview : parameters.getSupportedPreviewSizes()) {
                if (preview.width == size.x && preview.height == size.y) {
                    listed = preview;
                    break;
                }
            }
            if (listed == null) {
                // MediaRecorder refuses a size the camera can't preview at, and reports it.
                return;
            }
            restartPreviewAt(camera, listed);
            mPreviewSizeBeforeRecording = own;
            installPreviewCallback();
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not preview at the recording's size", e);
        }
    }

    /**
     * Puts the preview back at its own size, with the picture size that follows it, once a
     * recording that moved it is over.
     *
     * @return whether the preview moved back, after which the preview callback has to be put on
     *     again to read frames at its size
     */
    private boolean restorePreviewSize() {
        Camera.Size own = mPreviewSizeBeforeRecording;
        mPreviewSizeBeforeRecording = null;
        Camera camera = mCamera;
        if (own == null || camera == null) {
            return false;
        }
        try {
            restartPreviewAt(camera, own);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not go back to its preview size", e);
            return false;
        }
    }

    /**
     * Stops the preview, sets it to one of the camera's sizes with the picture size that follows
     * the preview's shape, as opening the camera does, and starts it again. Streams are rebuilt
     * for the new size; the preview callback is left to the caller.
     *
     * @throws RuntimeException where the camera refuses the size, which leaves the preview
     *     running at the size it had
     */
    private void restartPreviewAt(@NonNull Camera camera, @NonNull Camera.Size size) {
        Camera.Parameters parameters = camera.getParameters();
        Camera.Size previous = mPreviewSize;
        camera.stopPreview();
        try {
            parameters.setPreviewSize(size.width, size.height);
            mPreviewSize = size;
            applyPictureSize(parameters);
            try {
                camera.setParameters(parameters);
            } catch (RuntimeException e) {
                mPreviewSize = previous;
                throw e;
            }
            transformPreview(getWidth(), getHeight(), size.width, size.height,
                    getRelativeCameraOrientation());
            SurfaceTexture texture = getSurfaceTexture();
            if (texture != null) {
                setPreviewBufferSize(this, texture, size.width, size.height);
            }
        } finally {
            camera.startPreview();
        }
        restartStreams();
    }

    /**
     * Lets go of a recorder that never started, and gives the camera back to this process, which
     * unlocking it for the recorder took away, with its own frame rates.
     */
    private void abandonRecorder() {
        MediaRecorder recorder = mVideoRecorder;
        mVideoRecorder = null;
        stopDrawingRecording();
        mRecordingTimeLapse = null;
        mHandler.removeCallbacks(mOwnDurationLimitReached);
        if (recorder != null) {
            recorder.release();
        }
        if (mRecordingThroughGl) {
            // The camera was never the recorder's.
            releaseFrameRate();
            return;
        }
        try {
            // Reconnected rather than locked: unlocking the camera made the camera service forget
            // this process's callbacks, and lock() takes the camera back without them, so the
            // next picture would be taken and never reported. A recorder that starts reconnects
            // the camera for the app itself.
            mCamera.reconnect();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Could not take the camera back from the recorder", e);
        }
        releaseFrameRate();
        if (restorePreviewSize()) {
            installPreviewCallback();
        }
    }

    /**
     * The best profile the open camera has at the requested quality, stepping down until one
     * exists.
     *
     * <p>Every profile is fetched for the camera actually in use. The single-argument overload
     * returns the first back-facing camera's profile whatever camera is open, so on the front
     * camera it hands MediaRecorder a size and encoder configuration belonging to a different
     * sensor - which is one way to get a recording full of green lines.</p>
     */
    @NonNull
    private CamcorderProfile chooseProfile() {
        return chooseProfile(getQuality());
    }

    /**
     * The camera's own size for a recording at the quality, as {@link #startRecording} chooses
     * it. A recording drawn through GL is then cut to the view's shape, which this leaves out, as
     * the other backends do: the size names the quality, and the cut follows the view.
     */
    @Override
    @MainThread
    @RequiresApi(21)
    @Nullable
    public Size getVideoSize(@NonNull CameraView.Quality quality) {
        Point size = cameraRecordingSize(chooseProfile(quality));
        return new Size(size.x, size.y);
    }

    /**
     * The open camera's own profile for a quality, stepping down to the next it has. See
     * {@link #chooseProfile()}.
     */
    @NonNull
    private CamcorderProfile chooseProfile(@NonNull CameraView.Quality quality) {
        switch (quality) {
            case MAX:
                if (CamcorderProfile.hasProfile(mActiveCamera, CamcorderProfile.QUALITY_HIGH)) {
                    return CamcorderProfile.get(mActiveCamera, CamcorderProfile.QUALITY_HIGH);
                }
                // Fall-through
            case HIGH:
                if (CamcorderProfile.hasProfile(mActiveCamera, CamcorderProfile.QUALITY_1080P)) {
                    return CamcorderProfile.get(mActiveCamera, CamcorderProfile.QUALITY_1080P);
                }
                // Fall-through
            case MEDIUM:
                if (CamcorderProfile.hasProfile(mActiveCamera, CamcorderProfile.QUALITY_720P)) {
                    return CamcorderProfile.get(mActiveCamera, CamcorderProfile.QUALITY_720P);
                }
                // Fall-through
            case LOW:
                if (CamcorderProfile.hasProfile(mActiveCamera, CamcorderProfile.QUALITY_480P)) {
                    return CamcorderProfile.get(mActiveCamera, CamcorderProfile.QUALITY_480P);
                }
                // Fall-through
            default:
                return CamcorderProfile.get(mActiveCamera, CamcorderProfile.QUALITY_LOW);
        }
    }

    /**
     * Chooses a recording's sound input, apart from this class so that it names no class the
     * old API's oldest platforms lack.
     */
    @RequiresApi(28)
    private static final class Inputs {
        private Inputs() {}

        /** Records from the sound input the app chose, if it chose one. */
        static void choose(@NonNull MediaRecorder recorder, @NonNull ICameraModule module) {
            AudioDeviceInfo input = module.getAudioInput();
            if (input != null && !recorder.setPreferredDevice(input)) {
                Log.w(TAG, "The audio input " + input.getProductName() + " was refused");
            }
        }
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

    /** The codec asked for, where this device has an encoder for it, or AUTO. */
    @NonNull
    private CameraView.VideoCodec videoCodec() {
        CameraView.VideoCodec asked = getVideoCodec();
        if (!getSupportedVideoCodecs().contains(asked)) {
            Log.w(TAG, "No encoder for " + asked + "; recording with the camera's own");
            return CameraView.VideoCodec.AUTO;
        }
        return asked;
    }

    /** The frame rates the open camera holds steady, slowest first. */
    @MainThread
    @NonNull
    @Override
    public List<Integer> getSupportedVideoFrameRates() {
        if (mCamera == null) {
            return Collections.emptyList();
        }
        List<int[]> ranges;
        try {
            ranges = mCamera.getParameters().getSupportedPreviewFpsRange();
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
        if (ranges == null) {
            return Collections.emptyList();
        }
        List<int[]> bounds = new ArrayList<>();
        for (int[] range : ranges) {
            // This API counts in thousandths of a frame.
            bounds.add(new int[] {range[Camera.Parameters.PREVIEW_FPS_MIN_INDEX] / 1000,
                    range[Camera.Parameters.PREVIEW_FPS_MAX_INDEX] / 1000});
        }
        return VideoFormats.fixedFrameRates(bounds);
    }

    /**
     * Gives the camera back the preview frame rate range it had before a recording, once the
     * recording has ended or failed to start. MediaRecorder leaves the camera at its widest
     * range, which lets a dim scene's preview fall to 5 fps until the camera reopens, and the
     * steady rate held for the recording goes too.
     */
    @MainThread
    private void releaseFrameRate() {
        int[] before = mFpsRangeBeforeRecording;
        mFpsRangeBeforeRecording = null;
        if (mCamera == null) {
            return;
        }
        if (before == null) {
            applyPreviewFpsRange(mCamera);
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            parameters.setPreviewFpsRange(before[Camera.Parameters.PREVIEW_FPS_MIN_INDEX],
                    before[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]);
            mCamera.setParameters(parameters);
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not take its preview frame rate range back", e);
        }
    }

    /**
     * Holds the camera to a steady frame rate for the recording just started, rather than letting
     * a dim scene slow it: the rate asked for, or else {@link #recordingFpsRange}.
     *
     * <p>Only once the recorder has started: as it starts, MediaRecorder hands the camera its
     * frame rate alone, which the camera service turns into the listed range with the lowest
     * floor that reaches it, whatever range was set before (15 to 30 fps on a Galaxy S25 Ultra,
     * 5 to 30 on the API 37 emulator).</p>
     *
     * @param framesPerSecond the steady rate asked for, or 0 for none
     */
    @MainThread
    private void holdFrameRate(int framesPerSecond) {
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            int[] range = framesPerSecond > 0
                    ? new int[] {framesPerSecond * 1000, framesPerSecond * 1000}
                    : recordingFpsRange(parameters.getSupportedPreviewFpsRange());
            if (range == null) {
                return;
            }
            parameters.setPreviewFpsRange(range[Camera.Parameters.PREVIEW_FPS_MIN_INDEX],
                    range[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]);
            mCamera.setParameters(parameters);
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not hold a steady frame rate", e);
        }
    }

    /**
     * True from API 21 wherever GL runs: the camera then writes into a renderer, which draws the
     * preview and a recording, the recording into MediaRecorder's surface. Before API 21
     * MediaRecorder takes its frames from the camera itself, so nothing can draw on them.
     */
    @Override
    public boolean isFrameEffectSupported() {
        return Build.VERSION.SDK_INT >= 21 && !mGlUnavailable;
    }

    @Override
    public void setFrameRenderer(@Nullable FrameRenderer renderer) {
        super.setFrameRenderer(renderer);
        onMainThread(this::applyFrameEffect);
    }

    @Override
    public void setCameraTextureProvider(@Nullable CameraTextureProvider provider) {
        super.setCameraTextureProvider(provider);
        onMainThread(this::applyFrameEffect);
    }

    /** Runs the action now on the main thread, or posts it there from any other. */
    private void onMainThread(@NonNull Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mHandler.post(action);
        }
    }

    /**
     * True where the latest recording was drawn through GL, as the preview shows it: from API 21
     * wherever GL runs, since a front camera's frames go through it. Below API 21 the recorder
     * takes the camera's frames itself, unmirrored, and can tag the file only with a turn, so
     * the file stays unmirrored.
     */
    @Override
    public boolean isFrontVideoMirrored() {
        return mRecordingThroughGl;
    }

    /**
     * True where a recording is drawn through GL, from API 21 wherever GL runs for the open
     * camera, and the picture is the next frame drawn: to the camera there is no recording, so
     * a still of its own would stop the frames until it is taken. Otherwise where the camera's
     * parameters say it takes a picture during a recording it writes itself.
     */
    @Override
    public boolean isSnapshotWhileRecordingSupported() {
        return mCamera != null
                && ((Build.VERSION.SDK_INT >= 21 && mEffect != null) || mVideoSnapshotSupported);
    }

    /**
     * Whether the frames have to go through GL: while anything draws them; wherever there is
     * another camera, so that a recording drawn into MediaRecorder's surface can be carried on to
     * it through a lens switch; and on a camera whose own recording wouldn't show what its
     * preview does, so that a recording is drawn as the preview is. One the camera hands
     * MediaRecorder itself belongs to that camera. Moving the frames means opening the camera
     * again, so it happens as the camera opens, or as a setting that changes the answer is set.
     */
    @MainThread
    private boolean wantsEffect() {
        return isFrameEffectSupported() && (drawsFrames() || Camera.getNumberOfCameras() > 1
                || recordingMissesThePreview());
    }

    /** Whether anything draws the frames, which pictures are then drawn through as well. */
    @MainThread
    private boolean drawsFrames() {
        return getFrameRenderer() != null || getCameraTextureProvider() != null;
    }

    /**
     * Whether a recording the camera wrote into the recorder itself would differ from the
     * preview: a front camera's, which it writes unmirrored, or one whose size hasn't the view's
     * shape where outputs take it.
     */
    @MainThread
    private boolean recordingMissesThePreview() {
        if (mCamera == null) {
            return false;
        }
        if (isUsingFrontFacingCamera()) {
            return true;
        }
        try {
            return viewShapedRecording(cameraRecordingSize(chooseProfile())) != null;
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not say what it records at", e);
            return false;
        }
    }

    /**
     * The sizes a recording the camera writes itself may take, or null for its profile's. The
     * view's shape only from sizes the camera lists for recording: one that records its preview's
     * frames would have its preview moved to another size while it runs.
     */
    @MainThread
    @Nullable
    private List<Point> recordingSizes() {
        return outputRatio() > 0 ? listedVideoSizes()
                : matchesViewShape() ? ownVideoSizes() : null;
    }

    /** The size the camera records at when it writes into the recorder itself. */
    @MainThread
    @NonNull
    private Point cameraRecordingSize(@NonNull CamcorderProfile profile) {
        List<Point> videoSizes = recordingSizes();
        Point shaped = videoSizes == null ? null
                : shapedVideoSize(videoSizes, profile.videoFrameWidth, profile.videoFrameHeight);
        return shaped != null ? shaped
                : new Point(profile.videoFrameWidth, profile.videoFrameHeight);
    }

    /**
     * The middle of a recording, in the view's shape as the file is shown, where outputs take the
     * view's shape and the recording hasn't it; null where it has, or outputs don't. Each side
     * is even, which every encoder takes. Drawn through GL, the preview's frame is cut to it as
     * the view cuts the preview, so the file shows what the preview did.
     *
     * @param recording the size the camera would record at, in the sensor's orientation
     */
    @MainThread
    @Nullable
    @VisibleForTesting
    Point viewShapedRecording(@NonNull Point recording) {
        if (!matchesViewShape()) {
            return null;
        }
        Rect cut = PictureCrop.centerCrop(recording.x, recording.y,
                getRelativeCameraOrientation(false /* isPreview */), getWidth(), getHeight());
        if (cut == null || cut.width() < 2 || cut.height() < 2) {
            return null;
        }
        return new Point(cut.width() / 2 * 2, cut.height() / 2 * 2);
    }

    /**
     * The preview size for frames drawn through GL, which a recording is cut from: the size
     * chosen for the view, or a larger one where the middle of that, in the recording's shape, is
     * smaller than the recording, which would be scaled up from it.
     *
     * @param chosen the size chosen for the view
     */
    @MainThread
    @NonNull
    private Camera.Size previewSizeForRecording(@NonNull List<Camera.Size> choices,
            @NonNull Camera.Size chosen) {
        Point recorded;
        try {
            Point written = cameraRecordingSize(chooseProfile());
            // Cut to the view's shape where it is drawn so.
            Point cut = viewShapedRecording(written);
            recorded = cut != null ? cut : written;
        } catch (RuntimeException e) {
            Log.w(TAG, "Camera would not say what it records at", e);
            return chosen;
        }
        Point preview = previewForRecording(toPoints(choices), new Point(chosen.width,
                chosen.height), recorded);
        if (middleWidth(preview, recorded) < recorded.x) {
            Log.w(TAG, "No preview size holds a " + recorded.x + "x" + recorded.y
                    + " recording; it is drawn scaled up from " + preview.x + "x" + preview.y);
        }
        for (Camera.Size size : choices) {
            if (size.width == preview.x && size.height == preview.y) {
                return size;
            }
        }
        return chosen;
    }

    /**
     * The preview size a recording drawn through GL is cut from, in the sensor's orientation.
     * Drawn from the preview's frames, a recording holds no more detail than their middle in its
     * shape, so the preview is the smallest listed size whose middle is at least the recording's
     * size: one in the shape already chosen, or in the recording's. Either shows the same field
     * of view in that middle, since a camera fills each stream with the largest middle of its
     * sensor in the stream's shape. Where none is that large, the one whose middle is largest.
     *
     * @param chosen the size chosen for the view, which is kept where its middle holds the
     *     recording
     * @param recorded the recording's size
     */
    @VisibleForTesting
    @NonNull
    static Point previewForRecording(@NonNull List<Point> choices, @NonNull Point chosen,
            @NonNull Point recorded) {
        if (middleWidth(chosen, recorded) >= recorded.x) {
            return chosen;
        }
        Point smallestHolding = null;
        Point largestMiddle = chosen;
        for (Point option : choices) {
            if (!sameShape(option, chosen) && !sameShape(option, recorded)) {
                continue;
            }
            long middle = middleWidth(option, recorded);
            if (middle >= recorded.x && (smallestHolding == null
                    || (long) option.x * option.y < (long) smallestHolding.x * smallestHolding.y)) {
                smallestHolding = option;
            }
            if (middle > middleWidth(largestMiddle, recorded)) {
                largestMiddle = option;
            }
        }
        return smallestHolding != null ? smallestHolding : largestMiddle;
    }

    /** The width of the middle of a frame in a recording's shape. */
    private static long middleWidth(@NonNull Point frame, @NonNull Point recorded) {
        // Where the recording is the wider of the two, its middle is the frame's full width.
        if ((long) recorded.x * frame.y >= (long) frame.x * recorded.y) {
            return frame.x;
        }
        return (long) frame.y * recorded.x / recorded.y;
    }

    /** Whether two sizes have the same shape, to within 1%. */
    private static boolean sameShape(@NonNull Point a, @NonNull Point b) {
        // |a.x / a.y - b.x / b.y| <= 0.01, multiplied through by 100 * a.y * b.y.
        return 100 * Math.abs((long) a.x * b.y - (long) a.y * b.x) <= (long) a.y * b.y;
    }

    /**
     * Takes on a new renderer or texture provider. A renderer swapped for another is drawn from
     * the next frame; anything that changes whether the camera writes into GL, or into which
     * texture, reopens an open camera, as a lens switch does, since the camera's preview has to
     * be built again for it. A recording keeps its route until it ends.
     */
    @MainThread
    private void applyFrameEffect() {
        LegacyEffect effect = mEffect;
        boolean wanted = wantsEffect();
        if (Build.VERSION.SDK_INT >= 21 && effect != null && wanted
                && effect.getCameraTextureProvider() == getCameraTextureProvider()) {
            effect.setFrameRenderer(getFrameRenderer());
            return;
        }
        if ((effect == null && !wanted) || mCamera == null || isRecording()) {
            return;
        }
        close();
        open();
    }

    /**
     * Points the camera through GL at the view where {@link #wantsEffect} says the frames go
     * through it, starting the renderer for it. Otherwise the camera writes into the view, as it
     * was pointed as it opened.
     */
    @MainThread
    private void routePreview() throws IOException {
        SurfaceTexture texture = getSurfaceTexture();
        if (Build.VERSION.SDK_INT < 21 || texture == null || !wantsEffect()) {
            return;
        }
        // Still running where a lens switch carried a recording on to this camera.
        LegacyEffect effect = mEffect;
        if (effect == null) {
            effect = LegacyEffect.start(getFrameRenderer(), getCameraTextureProvider());
        }
        if (effect == null) {
            // A device whose driver gives no context still has a camera to show.
            Log.w(TAG, "GL will not run here, so the frames are shown as the camera writes them");
            mGlUnavailable = true;
            return;
        }
        mEffect = effect;
        effect.show(mCamera, texture, getPreviewWidth(), getPreviewHeight(),
                shownRotation(getRelativeCameraOrientation()), isUsingFrontFacingCamera());
        Point recorded = mRecordedSize;
        if (isRecording() && recorded != null) {
            // This camera's frames are turned for the display as it was when the recording
            // started, which is what the file's tag says, and shown as this camera's preview
            // shows them then.
            effect.carryRecording(new Size(recorded.x, recorded.y), getPreviewWidth(),
                    getPreviewHeight(), mRecordingOrientation,
                    getRelativeImageOrientation(mRecordingDisplayRotation, getSensorOrientation(),
                            isUsingFrontFacingCamera(), false),
                    isUsingFrontFacingCamera());
        }
    }

    /**
     * Holds a camera that a lens switch carried a recording on to at the steady frame rate a
     * recording starts at, as the camera it started on was held, and keeps this camera's own
     * range to put back when the recording ends.
     */
    @MainThread
    private void holdCarriedFrameRate() {
        if (!isRecording() || mRecordedSize == null) {
            return;
        }
        mFpsRangeBeforeRecording = previewFpsRangeOf(mCamera);
        holdFrameRate(getTimeLapseSpeed() == 1 ? steadyFrameRate() : 0);
    }

    /** Ends a recording that a lens switch carried on to a camera that would not open. */
    @MainThread
    private void stopCarriedRecording() {
        if (isRecording() && mRecordedSize != null) {
            Log.w(TAG, "The camera a recording was carried on to would not open; stopping it");
            stopRecording();
        }
    }

    /**
     * How far the camera's frame is turned clockwise to be shown before it is mirrored, from the
     * display orientation the camera was given. The camera mirrors a front camera's frame before
     * it turns it, so that turn runs the other way.
     */
    @VisibleForTesting
    static int shownRotation(int displayOrientation, boolean frontFacing) {
        return frontFacing ? (360 - displayOrientation) % 360 : displayOrientation;
    }

    /** {@link #shownRotation(int, boolean)} for the camera in use. */
    private int shownRotation(int displayOrientation) {
        return shownRotation(displayOrientation, isUsingFrontFacingCamera());
    }

    /** Stops the renderer, once the camera no longer writes into it. */
    @MainThread
    private void stopFrameEffect() {
        Runnable stop = stopFrameEffectLater();
        if (stop != null) {
            stop.run();
        }
    }

    /**
     * Stops drawing through the renderer, and returns its teardown, to run once the camera no
     * longer writes into it; or null if there is nothing to tear down yet.
     */
    @MainThread
    @Nullable
    private Runnable stopFrameEffectLater() {
        LegacyEffect effect = mEffect;
        mEffect = null;
        if (Build.VERSION.SDK_INT >= 21 && effect != null) {
            return effect.stopDrawing();
        }
        return null;
    }

    /**
     * Draws the recording into the prepared recorder's surface, through the renderer the preview
     * is drawn through.
     *
     * @param recorded the size the recorder was set to, in the sensor's orientation
     */
    @MainThread
    @RequiresApi(21)
    private void drawRecording(@NonNull Point recorded) {
        LegacyEffect effect = mEffect;
        if (effect == null) {
            return;
        }
        mRecordedSize = recorded;
        mRecordingDisplayRotation = getDisplayRotation();
        mRecordingOrientation = getRelativeCameraOrientation(false /* isPreview */);
        effect.record(mVideoRecorder.getSurface(), new Size(recorded.x, recorded.y),
                getPreviewWidth(), getPreviewHeight(), mRecordingOrientation,
                isUsingFrontFacingCamera(), mRecordingTimeLapse);
    }

    /**
     * The renderer the frames go through now, whether or not anything draws on them; or null.
     * Pictures are drawn through {@link #getDrawingEffect} only.
     */
    @RequiresApi(21)
    @Nullable
    LegacyEffect getEffect() {
        return mEffect;
    }

    /**
     * The renderer while something draws the frames, which draws pictures too; or null. Frames
     * that go through GL only so a recording can be carried on through a lens switch leave the
     * camera's own JPEG as it is.
     */
    @RequiresApi(21)
    @Nullable
    LegacyEffect getDrawingEffect() {
        return drawsFrames() ? mEffect : null;
    }

    /** Stops drawing into the recorder's surface, if anything was. */
    @MainThread
    private void stopDrawingRecording() {
        mRecordedSize = null;
        if (Build.VERSION.SDK_INT >= 21 && mEffect != null) {
            mEffect.stopRecording();
        }
    }

    /**
     * Delivers a recording MediaRecorder ended on its own at a duration or size limit.
     *
     * <p>Capturing has already stopped by this point, but the file is only finalized by stop(),
     * so finish it the way an explicit stopRecording() would. Posted because the callback arrives
     * on MediaRecorder's own thread.</p>
     */
    private void finishLimitedRecording() {
        onRecorderStoppedItself();
        new Handler(Looper.getMainLooper()).post(() -> {
            if (isRecording()) {
                stopRecording();
            }
        });
    }

    @Override
    public void stopRecording() {
        mHandler.removeCallbacks(mOwnDurationLimitReached);
        if (mVideoRecorder == null && holdsRecording()) {
            for (int i = mHeldCaptures.size() - 1; i >= 0; i--) {
                if (mHeldCaptures.get(i).mVideo) {
                    mHeldCaptures.remove(i);
                }
            }
            onVideoFailed(new CameraError.Cancelled(
                    "The recording was stopped before the camera was open again"));
            return;
        }
        if (mVideoRecorder != null) {
            try {
                // MediaRecorder keeps the frames captured until stop() is called.
                onRecorderStopping();
                mVideoRecorder.stop();
                // A recording turns off the camera's preview callback, and leaves it off once
                // stopped, though it is still set on this side. Turning it back on makes the
                // camera build its streams again, which holds the main thread for 390 ms on a
                // Pixel 6 Pro, so it waits until the recording has been reported rather than
                // holding the recording's file back.
                awaitRecordingReport();
                showVideoConfirmation(mVideoFile);
            } catch (RuntimeException e) {
                Log.e(TAG, "Failed to stop video recorder. This can happen if a video is stopped too quickly. :(", e);
                onVideoFailed(CameraErrors.writeFailed(
                        "Could not finish the recording", mVideoFile, e));
            }
            // Before release(), which lets go of the surface being drawn into.
            stopDrawingRecording();
            // stop() leaves the recorder holding the microphone and its encoders until release(),
            // or until the garbage collector finalizes it.
            mVideoRecorder.release();
            mVideoRecorder = null;
            mRecordingTimeLapse = null;
            mRecordingPaused = false;
            releaseFrameRate();
            // Before the preview callback goes back on, so that it reads frames at that size.
            restorePreviewSize();
            // A recording that couldn't be finished has nothing to report first.
            if (!mCallbackAfterRecording) {
                installPreviewCallback();
            }
            // A renderer set or taken off during the recording changes the route now.
            applyFrameEffect();
        } else {
            onVideoFailed(new CameraError.Unknown("No recording was running"));
        }
    }

    /**
     * Whether a recording runs, or waits for the camera to reopen, as one asked of the other
     * backends counts from when it is asked for.
     */
    @Override
    public boolean isRecording() {
        return mVideoRecorder != null || holdsRecording();
    }

    /**
     * Whether the preview callback stays off until the recording just stopped is reported.
     * Main thread only.
     */
    private boolean mCallbackAfterRecording;

    /** Turns the preview callback back on for a recording never reported. */
    private final Runnable mCallbackAfterRecordingTimeout = this::restorePreviewCallback;

    /**
     * Leaves the preview callback off until the recording just stopped is reported, or for at
     * most {@link #CALLBACK_AFTER_RECORDING_MILLIS}, so that nothing reading preview frames goes
     * without them for longer.
     */
    @MainThread
    private void awaitRecordingReport() {
        mCallbackAfterRecording = true;
        mHandler.removeCallbacks(mCallbackAfterRecordingTimeout);
        mHandler.postDelayed(mCallbackAfterRecordingTimeout, CALLBACK_AFTER_RECORDING_MILLIS);
    }

    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Override
    protected void onVideoReported() {
        restorePreviewCallback();
    }

    /** Turns the preview callback back on, if it waited for a recording to be reported. */
    @MainThread
    private void restorePreviewCallback() {
        mHandler.removeCallbacks(mCallbackAfterRecordingTimeout);
        if (!mCallbackAfterRecording) {
            return;
        }
        mCallbackAfterRecording = false;
        installPreviewCallback();
    }

    /**
     * MediaRecorder pauses from API 24, but until API 30 it resumes with the sound it had queued
     * before the pause still to encode. Stamped from before the pause, that sound lands behind
     * what was already written, the file's writer gives up on it, and stop() fails: the
     * recording is lost. So a recording pauses here from API 30.
     *
     * <p>A time-lapse the camera writes pauses as any recording does: MediaRecorder keeps its
     * frames itself, and takes the time paused off them on the time-lapse's own scale. One drawn
     * through GL pauses its schedule rather than the recorder, which would take the time paused
     * off the frames after it on the scale they were taken at, behind the frames before it.</p>
     */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    @Override
    public boolean isRecordingPauseSupported() {
        return Build.VERSION.SDK_INT >= 30;
    }

    @MainThread
    @Override
    public void pauseRecording() {
        if (mVideoRecorder == null || !isRecordingPauseSupported()) {
            return;
        }
        try {
            long pausedNs = SystemClock.elapsedRealtimeNanos();
            if (mRecordingTimeLapse != null) {
                mRecordingTimeLapse.pause();
            } else {
                mVideoRecorder.pause();
            }
            mRecordingPaused = true;
            if (mOwnDurationLimitMillis > 0) {
                mHandler.removeCallbacks(mOwnDurationLimitReached);
                mLimitRemainingMillis -= SystemClock.uptimeMillis() - mLimitCountedFrom;
            }
            onRecorderPaused(pausedNs);
        } catch (IllegalStateException e) {
            Log.e(TAG, "Unable to pause the recording", e);
        }
    }

    @MainThread
    @Override
    public void resumeRecording() {
        if (mVideoRecorder == null || Build.VERSION.SDK_INT < 24) {
            return;
        }
        try {
            long resumedNs = SystemClock.elapsedRealtimeNanos();
            long keptNs;
            if (mRecordingTimeLapse != null) {
                // The schedule carries on as though the pause had not happened, keeping none of it.
                mRecordingTimeLapse.resume();
                keptNs = 0;
            } else {
                mVideoRecorder.resume();
                keptNs = MEDIA_RECORDER_PAUSE_KEPT_NS;
            }
            mRecordingPaused = false;
            onRecorderResumed(resumedNs, keptNs);
            if (mOwnDurationLimitMillis > 0) {
                mLimitCountedFrom = SystemClock.uptimeMillis();
                mHandler.postDelayed(mOwnDurationLimitReached, Math.max(0, mLimitRemainingMillis));
            }
        } catch (IllegalStateException e) {
            Log.e(TAG, "Unable to resume the recording", e);
        }
    }

    @Override
    public boolean isRecordingPaused() {
        return mVideoRecorder != null && mRecordingPaused;
    }

    /**
     * The focus mode the camera had before a subject was followed, put back once it is let go,
     * or null while no subject holds the camera's areas.
     */
    @Nullable
    private String mFocusModeBeforeSubject;

    /** Whether the subject's autofocus pass is running, on a camera without continuous focus. */
    private boolean mSubjectFocusRunning;

    @Override
    public void focus(Rect focus, Rect metering) {
        if (DEBUG) {
            Log.d(TAG, String.format("Focus: focus=%s, metering=%s", focus, metering));
        }
        if (mCamera == null) {
            Log.w(TAG, "Attempted to set focus but no camera found");
            return;
        }
        Rect focusedArea = mFocusedArea;
        boolean focusable = false;
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            // A fixed-focus camera, as many front cameras are, still meters where it is asked.
            // Only the focus is left out, and with it the report, since no focus will answer it.
            List<String> focusModes = parameters.getSupportedFocusModes();
            focusable = focusModes != null
                    && focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO);
            boolean meterable = parameters.getMaxNumMeteringAreas() > 0;
            if (!focusable && !meterable) {
                Log.w(TAG, "Neither focus nor metering is available on this camera");
                return;
            }

            if (focusable) {
                mCamera.cancelAutoFocus();
                parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                if (parameters.getMaxNumFocusAreas() > 0) {
                    parameters.setFocusAreas(
                            Collections.singletonList(new Camera.Area(focus, 1000)));
                }
            }

            mFocusedArea = new Rect(metering);
            if (getMetering() != CameraView.Metering.MATRIX) {
                // The app's metering stands, with a spot moved to the new point.
                applyMetering(parameters);
            } else if (meterable) {
                parameters.setMeteringAreas(Collections.singletonList(new Camera.Area(metering, 1000)));
            }

            mCamera.setParameters(parameters);
            // The scan below ends with the focus held there, in this mode.
            mFocusHeld = holdsFocus() && mSettled;
            if (!focusable) {
                return;
            }
            mCamera.autoFocus((success, camera) -> {
                if (DEBUG) {
                    Log.d(TAG, "AutoFocus: " + success);
                }
                // Not for a camera closed since, which may still report while it is released.
                if (camera == mCamera) {
                    onFocusCompleted(success);
                }
            });
        } catch (RuntimeException e) {
            // The camera service turns down parameters and autofocus while it is busy, as it can
            // be under load, so the camera keeps the point it had.
            Log.w(TAG, "The camera would not focus or meter there", e);
            mFocusedArea = focusedArea;
            if (!focusable) {
                return;
            }
            // The scan cancelled above took any held focus with it.
            mFocusHeld = false;
            // Reported as a focus that came to nothing, as CameraX reports one its camera fails,
            // so a reticle lets go now rather than wait out its timeout.
            onFocusRequested(focus);
            onFocusCompleted(false);
            return;
        }
        onFocusRequested(focus);
    }

    @Override
    public boolean isFocusSupported() {
        if (mCamera == null) {
            return false;
        }
        try {
            List<String> modes = mCamera.getParameters().getSupportedFocusModes();
            return modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_AUTO);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not tell whether the camera can focus", e);
            return false;
        }
    }

    /** Frames come from the preview callback, and the subject needs an area to focus or meter. */
    @Override
    public boolean isSubjectTrackingSupported() {
        if (mCamera == null) {
            return false;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            return parameters.getMaxNumFocusAreas() > 0 || parameters.getMaxNumMeteringAreas() > 0;
        } catch (RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Unable to ask whether this camera can follow a subject", e);
            return false;
        }
    }

    /**
     * Focuses and meters on the subject's area. Continuous focus follows an area by itself, so it
     * is used where the camera has it; otherwise each new area gets an autofocus pass, one at a
     * time, so that a moving subject does not keep cancelling the last before it lands.
     */
    @MainThread
    @Override
    protected void setSubjectArea(@Nullable Rect area) {
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            if (area == null) {
                if (mFocusModeBeforeSubject == null) {
                    return;
                }
                mCamera.cancelAutoFocus();
                mSubjectFocusRunning = false;
                parameters.setFocusMode(mFocusModeBeforeSubject);
                mFocusModeBeforeSubject = null;
                if (parameters.getMaxNumFocusAreas() > 0) {
                    parameters.setFocusAreas(null);
                }
                if (parameters.getMaxNumMeteringAreas() > 0) {
                    parameters.setMeteringAreas(null);
                }
                mCamera.setParameters(parameters);
                return;
            }

            if (mFocusModeBeforeSubject == null) {
                mFocusModeBeforeSubject = parameters.getFocusMode();
                String mode = subjectFocusMode(parameters.getSupportedFocusModes());
                if (mode != null) {
                    parameters.setFocusMode(mode);
                }
            }
            List<Camera.Area> areas = Collections.singletonList(new Camera.Area(area, 1000));
            if (parameters.getMaxNumFocusAreas() > 0) {
                parameters.setFocusAreas(areas);
            }
            if (parameters.getMaxNumMeteringAreas() > 0) {
                parameters.setMeteringAreas(areas);
            }
            mCamera.setParameters(parameters);
            if (Camera.Parameters.FOCUS_MODE_AUTO.equals(parameters.getFocusMode())
                    && !mSubjectFocusRunning) {
                mSubjectFocusRunning = true;
                mCamera.autoFocus((success, camera) -> mSubjectFocusRunning = false);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to move the subject's area", e);
        }
    }

    /** The focus mode that follows a subject best: continuous where the camera has it. */
    @Nullable
    static String subjectFocusMode(@Nullable List<String> supported) {
        if (supported == null) {
            return null;
        }
        if (supported.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
            return Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE;
        }
        if (supported.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
            return Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO;
        }
        if (supported.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
            return Camera.Parameters.FOCUS_MODE_AUTO;
        }
        return null;
    }

    @Override
    public void setZoomRatio(float zoomRatio) {
        if (mCamera == null) {
            // Nothing open to set, so it waits for open() to apply it.
            onZoomRatioApplied(zoomRatio);
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            float applied = applyZoom(parameters, zoomRatio);
            if (applied == mZoomRatio) {
                return;
            }
            mCamera.setParameters(parameters);
            onZoomRatioApplied(applied);
        } catch (RuntimeException e) {
            Log.w(TAG, "The camera would not zoom", e);
        }
    }

    /**
     * Writes the entry of the camera's zoom table nearest a ratio into its parameters.
     *
     * <p>This API takes an index into a table of ratios that differs per device, rather than a
     * ratio, so the nearest entry is the closest it can come.</p>
     *
     * @return the ratio the camera is at once the parameters are applied
     */
    private static float applyZoom(@NonNull Camera.Parameters parameters, float zoomRatio) {
        List<Integer> ratios = parameters.isZoomSupported() ? parameters.getZoomRatios() : null;
        if (ratios == null || ratios.isEmpty()) {
            return 1f;
        }
        int index = nearestZoomIndex(ratios, zoomRatio);
        parameters.setZoom(index);
        return ratios.get(index) / 100f;
    }

    /** The entry of a zoom table, given in hundredths, nearest a ratio. */
    static int nearestZoomIndex(@NonNull List<Integer> ratios, float zoomRatio) {
        int nearest = 0;
        for (int i = 1; i < ratios.size(); i++) {
            if (Math.abs(ratios.get(i) / 100f - zoomRatio)
                    < Math.abs(ratios.get(nearest) / 100f - zoomRatio)) {
                nearest = i;
            }
        }
        return nearest;
    }

    private void onZoomRatioApplied(float zoomRatio) {
        if (zoomRatio != mZoomRatio) {
            mZoomRatio = zoomRatio;
            onZoomChanged(zoomRatio);
        }
    }

    @Override
    public float getZoomRatio() {
        return mZoomRatio;
    }

    /** 1, which is where every zoom table starts. */
    @Override
    public float getMinZoomRatio() {
        return 1f;
    }

    @Override
    public float getMaxZoomRatio() {
        if (mCamera == null) {
            return 1f;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            List<Integer> ratios =
                    parameters.isZoomSupported() ? parameters.getZoomRatios() : null;
            return ratios == null || ratios.isEmpty()
                    ? 1f : Math.max(1f, ratios.get(ratios.size() - 1) / 100f);
        } catch (RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its zoom range", e);
            return 1f;
        }
    }

    /**
     * 1x, 2x and the far end of the zoom table.
     *
     * <p>This API publishes nothing about lenses or sensors, so there is nothing more to work stops
     * out from.</p>
     */
    @NonNull
    @Override
    public float[] getZoomPresets() {
        float maxZoomRatio = getMaxZoomRatio();
        return ZoomMath.presets(1f, maxZoomRatio, new float[] {2f, maxZoomRatio},
                false /* cropStop */);
    }

    /**
     * Sets the exposure compensation index, in the camera's own steps.
     *
     * <p>With no camera open there is no range to hold the index to, so it is kept as given and
     * clamped once one opens. An open camera that cannot compensate refuses it.</p>
     */
    @MainThread
    @Override
    public void setExposureCompensation(int exposureCompensation) {
        if (mCamera == null) {
            super.setExposureCompensation(exposureCompensation);
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            if (!offersExposureCompensation(parameters)) {
                Log.w(TAG,
                        "Ignoring exposure request because the active camera does not support it");
                return;
            }
            int clamped = clampExposureCompensation(parameters, exposureCompensation);
            if (clamped == parameters.getExposureCompensation()
                    && clamped == getExposureCompensation()) {
                return;
            }
            parameters.setExposureCompensation(clamped);
            mCamera.setParameters(parameters);
            super.setExposureCompensation(clamped);
        } catch (RuntimeException e) {
            Log.w(TAG, "The camera would not take the exposure compensation", e);
        }
    }

    @MainThread
    @Override
    public int getMinExposureCompensation() {
        Camera.Parameters parameters = exposureParameters();
        return parameters == null ? 0 : parameters.getMinExposureCompensation();
    }

    @MainThread
    @Override
    public int getMaxExposureCompensation() {
        Camera.Parameters parameters = exposureParameters();
        return parameters == null ? 0 : parameters.getMaxExposureCompensation();
    }

    @MainThread
    @Override
    public float getExposureCompensationStep() {
        Camera.Parameters parameters = exposureParameters();
        return parameters == null ? 0f : parameters.getExposureCompensationStep();
    }

    @MainThread
    @Override
    public boolean isExposureCompensationSupported() {
        return exposureParameters() != null;
    }

    /**
     * Refused while a camera that cannot light its flash continuously is open, as on the other
     * backends. A request made while closed is kept, and lit once a camera that can opens.
     */
    @MainThread
    @Override
    public void setTorchEnabled(boolean enabled) {
        List<String> modes = flashModes();
        if (enabled && mCamera != null
                && (modes == null || !modes.contains(Camera.Parameters.FLASH_MODE_TORCH))) {
            Log.w(TAG, "Ignoring torch request because the active camera has no torch");
            return;
        }
        super.setTorchEnabled(enabled);
        updateFlash();
    }

    /** Refused while a camera that cannot steady the picture is open, as on the other backends. */
    @MainThread
    @Override
    public void setStabilizationEnabled(boolean enabled) {
        if (enabled && mCamera != null && !isStabilizationSupported()) {
            Log.w(TAG, "Ignoring stabilization because the active camera does not support it");
            return;
        }
        super.setStabilizationEnabled(enabled);
        updateStabilization();
    }

    @MainThread
    @Override
    public void setStabilizationMode(@NonNull CameraView.StabilizationMode mode) {
        super.setStabilizationMode(mode);
        updateStabilization();
    }

    /** Whether the open camera steadies its video, as its parameters say. */
    @MainThread
    @Override
    public boolean isStabilizationSupported() {
        if (mCamera == null || Build.VERSION.SDK_INT < 15) {
            return false;
        }
        try {
            return mCamera.getParameters().isVideoStabilizationSupported();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not tell whether the camera steadies its video", e);
            return false;
        }
    }

    /** OFF, and the standard mode where the camera steadies its video. */
    @MainThread
    @NonNull
    @Override
    public Set<CameraView.StabilizationMode> getSupportedStabilizationModes() {
        if (!isStabilizationSupported()) {
            return super.getSupportedStabilizationModes();
        }
        return EnumSet.of(CameraView.StabilizationMode.OFF, CameraView.StabilizationMode.STANDARD);
    }

    @NonNull
    @Override
    protected CameraView.StabilizationMode bestStabilizationMode() {
        return isStabilizationSupported()
                ? CameraView.StabilizationMode.STANDARD : CameraView.StabilizationMode.OFF;
    }

    /** Applies stabilization, as it now stands, to the open camera. */
    @MainThread
    private void updateStabilization() {
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            if (applyStabilization(parameters)) {
                mCamera.setParameters(parameters);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "The camera would not take the stabilization", e);
        }
    }

    /**
     * Writes video stabilization into a camera's parameters, on where any mode but OFF is set and
     * the camera offers it. The old API has one kind, which steadies the recording.
     *
     * @return whether the camera offers it, so the parameters changed
     */
    private boolean applyStabilization(@NonNull Camera.Parameters parameters) {
        if (Build.VERSION.SDK_INT < 15 || !parameters.isVideoStabilizationSupported()) {
            return false;
        }
        parameters.setVideoStabilization(getStabilizationMode() != CameraView.StabilizationMode.OFF);
        return true;
    }

    @Override
    protected boolean hasActiveCamera() {
        return mCamera != null;
    }

    /** Refused while a camera without low-light boost is open, as on the other backends. */
    @MainThread
    @Override
    public void setLowLightBoostEnabled(boolean enabled) {
        if (enabled && mCamera != null && !isLowLightBoostSupported()) {
            Log.w(TAG, "Ignoring low-light boost because the active camera does not support it");
            return;
        }
        super.setLowLightBoostEnabled(enabled);
    }

    /** Holds auto-exposure, white balance and focus, or frees them, on the open camera. */
    @MainThread
    @Override
    protected void onLocksChanged() {
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            if (applyExposureLock(parameters)) {
                mCamera.setParameters(parameters);
                // Read back, since a driver may take the parameters and not the lock.
                Camera.Parameters applied = mCamera.getParameters();
                Log.i(TAG, "The camera's exposure lock is " + applied.getAutoExposureLock()
                        + ", its white balance lock " + applied.getAutoWhiteBalanceLock());
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "The camera would not hold its exposure", e);
        }
        boolean focus = holdsFocus() && mSettled;
        if (focus != mFocusHeld) {
            holdFocus(focus);
        }
    }

    /**
     * Holds the focus where it is, by finishing one focus scan and staying in a mode that does not
     * scan again, or lets the camera focus continuously again where it can.
     */
    @MainThread
    private void holdFocus(boolean hold) {
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            List<String> modes = parameters.getSupportedFocusModes();
            if (modes == null || !modes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                mFocusHeld = hold;
                return;
            }
            mCamera.cancelAutoFocus();
            if (hold) {
                parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                mCamera.setParameters(parameters);
                mCamera.autoFocus((success, camera) -> {
                    if (DEBUG) Log.d(TAG, "Focus held, " + (success ? "in focus" : "unfocused"));
                });
            } else if (modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                mCamera.setParameters(parameters);
            }
            mFocusHeld = hold;
        } catch (RuntimeException e) {
            Log.w(TAG, "The camera would not " + (hold ? "hold" : "free") + " its focus", e);
        }
    }

    /** Whether the open camera can hold its white balance, as its parameters say. */
    @MainThread
    @Override
    public boolean canLockWhiteBalance() {
        if (mCamera == null) {
            return false;
        }
        try {
            return mCamera.getParameters().isAutoWhiteBalanceLockSupported();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not tell whether the camera can hold its white balance", e);
            return false;
        }
    }

    /** Every metering but the whole frame needs a camera that takes metering areas. */
    @MainThread
    @NonNull
    @Override
    public Set<CameraView.Metering> getSupportedMetering() {
        if (mCamera == null) {
            return super.getSupportedMetering();
        }
        try {
            if (mCamera.getParameters().getMaxNumMeteringAreas() > 0) {
                return Collections.unmodifiableSet(EnumSet.allOf(CameraView.Metering.class));
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not tell whether the camera takes metering areas", e);
        }
        return super.getSupportedMetering();
    }

    @MainThread
    @Override
    protected void onMeteringChanged() {
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            if (applyMetering(parameters)) {
                mCamera.setParameters(parameters);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "The camera would not meter as asked", e);
        }
    }

    /**
     * Writes the metering areas into a camera's parameters: none for the whole frame, so the
     * camera meters as it does by itself or where it was last tapped.
     *
     * @return whether the camera takes metering areas
     */
    private boolean applyMetering(@NonNull Camera.Parameters parameters) {
        int max = parameters.getMaxNumMeteringAreas();
        if (max <= 0) {
            return false;
        }
        if (getMetering() == CameraView.Metering.MATRIX) {
            // Left as it is: the camera's own, or the tapped point's.
            return false;
        }
        List<Camera.Area> areas = new ArrayList<>();
        for (MeteringAreas.Area area : MeteringAreas.forMetering(getMetering(), mFocusedArea, max)) {
            areas.add(new Camera.Area(area.rect, area.weight));
        }
        parameters.setMeteringAreas(areas);
        return true;
    }

    /** Applies a new white balance preset to the open camera; colour temperatures it can't take. */
    @MainThread
    @Override
    protected void onWhiteBalanceChanged() {
        if (mCamera == null) {
            return;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            if (applyWhiteBalance(parameters)) {
                mCamera.setParameters(parameters);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "The camera would not take the white balance", e);
        }
    }

    @MainThread
    @NonNull
    @Override
    public Set<CameraView.WhiteBalance> getSupportedWhiteBalances() {
        Set<CameraView.WhiteBalance> presets = super.getSupportedWhiteBalances();
        if (mCamera == null) {
            return presets;
        }
        try {
            List<String> offered = mCamera.getParameters().getSupportedWhiteBalance();
            if (offered != null) {
                for (CameraView.WhiteBalance preset : CameraView.WhiteBalance.values()) {
                    if (offered.contains(whiteBalanceName(preset))) {
                        presets.add(preset);
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not tell which white balances the camera offers", e);
        }
        return presets;
    }

    /**
     * Writes the white balance preset into a camera's parameters, or auto for one it doesn't
     * offer. This API balances for no colour temperature of the app's.
     *
     * @return whether the camera balances white by the parameters at all
     */
    private boolean applyWhiteBalance(@NonNull Camera.Parameters parameters) {
        List<String> offered = parameters.getSupportedWhiteBalance();
        if (offered == null) {
            return false;
        }
        String name = whiteBalanceName(getWhiteBalance());
        parameters.setWhiteBalance(offered.contains(name) ? name
                : Camera.Parameters.WHITE_BALANCE_AUTO);
        return true;
    }

    /** The old camera API's name for a preset. */
    @NonNull
    private static String whiteBalanceName(@NonNull CameraView.WhiteBalance preset) {
        switch (preset) {
            case DAYLIGHT:
                return Camera.Parameters.WHITE_BALANCE_DAYLIGHT;
            case CLOUDY:
                return Camera.Parameters.WHITE_BALANCE_CLOUDY_DAYLIGHT;
            case SHADE:
                return Camera.Parameters.WHITE_BALANCE_SHADE;
            case TWILIGHT:
                return Camera.Parameters.WHITE_BALANCE_TWILIGHT;
            case TUNGSTEN:
                return Camera.Parameters.WHITE_BALANCE_INCANDESCENT;
            case FLUORESCENT:
                return Camera.Parameters.WHITE_BALANCE_FLUORESCENT;
            case WARM_FLUORESCENT:
                return Camera.Parameters.WHITE_BALANCE_WARM_FLUORESCENT;
            case AUTO:
            default:
                return Camera.Parameters.WHITE_BALANCE_AUTO;
        }
    }

    /** Whether the open camera can hold its exposure, as its parameters say. */
    @MainThread
    @Override
    public boolean canLockExposure() {
        if (mCamera == null) {
            return false;
        }
        try {
            return mCamera.getParameters().isAutoExposureLockSupported();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not tell whether the camera can hold its exposure", e);
            return false;
        }
    }

    /**
     * Writes the exposure lock into a camera's parameters, for whichever of auto-exposure and
     * auto white balance it can hold.
     *
     * @return whether the camera can hold either
     */
    private boolean applyExposureLock(@NonNull Camera.Parameters parameters) {
        boolean any = false;
        if (parameters.isAutoExposureLockSupported()) {
            parameters.setAutoExposureLock(holdsAutoExposure() && mSettled);
            any = true;
        }
        if (parameters.isAutoWhiteBalanceLockSupported()) {
            parameters.setAutoWhiteBalanceLock(holdsAutoWhiteBalance() && mSettled);
            any = true;
        }
        return any;
    }

    /**
     * Writes the exposure index into a camera's parameters, held to its range.
     *
     * @return the index the camera is at once the parameters are applied, or null for a camera
     *     that cannot compensate, which keeps the index for the next camera that can
     */
    @Nullable
    private Integer applyExposureCompensation(@NonNull Camera.Parameters parameters) {
        if (!offersExposureCompensation(parameters)) {
            return null;
        }
        int clamped = clampExposureCompensation(parameters, getExposureCompensation());
        parameters.setExposureCompensation(clamped);
        return clamped;
    }

    private static int clampExposureCompensation(
            @NonNull Camera.Parameters parameters, int exposureCompensation) {
        return Math.max(parameters.getMinExposureCompensation(),
                Math.min(exposureCompensation, parameters.getMaxExposureCompensation()));
    }

    /** The open camera's parameters, where it can compensate exposure, or null. */
    @Nullable
    private Camera.Parameters exposureParameters() {
        if (mCamera == null) {
            return null;
        }
        try {
            Camera.Parameters parameters = mCamera.getParameters();
            return offersExposureCompensation(parameters) ? parameters : null;
        } catch (RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its exposure compensation", e);
            return null;
        }
    }

    /**
     * Whether a camera can compensate exposure. This API reports a range of 0 to 0 for one that
     * cannot; a range that stops at zero on either side counts as none too, which is where the
     * other backends draw the line.
     */
    static boolean offersExposureCompensation(@NonNull Camera.Parameters parameters) {
        return parameters.getMinExposureCompensation() != 0
                && parameters.getMaxExposureCompensation() != 0;
    }

    @Override
    public boolean isFaceDetectionSupported() {
        return mCamera != null
                && mCamera.getParameters().getMaxNumDetectedFaces() > 0;
    }

    @Override
    protected boolean setFaceDetectionEnabled(boolean enabled) {
        if (mCamera == null) {
            return !enabled;
        }
        if (!enabled) {
            try {
                mCamera.setFaceDetectionListener(null);
                mCamera.stopFaceDetection();
            } catch (RuntimeException error) {
                // Throws if detection was never started, which is not a failure to stop.
                if (DEBUG) Log.d(TAG, "Face detection was not running", error);
            }
            return true;
        }
        if (!isFaceDetectionSupported()) {
            return false;
        }
        mCamera.setFaceDetectionListener((faces, camera) -> onFacesDetected(
                translate(faces), faceToViewTransform()));
        try {
            mCamera.startFaceDetection();
        } catch (RuntimeException error) {
            Log.w(TAG, "Camera refused to start face detection", error);
            mCamera.setFaceDetectionListener(null);
            return false;
        }
        return true;
    }

    @NonNull
    private static List<Face> translate(@Nullable Camera.Face[] faces) {
        if (faces == null) {
            return Collections.emptyList();
        }
        List<Face> translated = new ArrayList<>(faces.length);
        for (Camera.Face face : faces) {
            if (face == null || face.rect == null) {
                continue;
            }
            translated.add(Face.create(face.rect, face.score, face.id,
                    face.leftEye, face.rightEye, face.mouth));
        }
        return translated;
    }

    /**
     * Maps face bounds onto the view.
     *
     * <p>The old API reports faces in a fixed square from -1000 to 1000 that covers the field of
     * view as it is currently displayed, so the rotation the preview needed has already been
     * applied and only the scale into the view is left.</p>
     */
    @NonNull
    private Matrix faceToViewTransform() {
        return TransformMath.centerCrop(new RectF(-1000f, -1000f, 1000f, 1000f),
                0 /* already in display orientation */,
                false /* and already mirrored if the lens is */,
                getView().getWidth(), getView().getHeight());
    }

    @Override
    public void toggleCamera() {
        boolean shouldOpen = isOpenOrOpening();
        closeCarryingRecording();
        mActiveCamera = cameraAcross();
        if (shouldOpen) {
            open();
        }
    }

    /**
     * The camera a toggle goes to: the first one facing the other way, as
     * {@link #setLensFacing} picks it. A phone can list a second front camera to the old API
     * (back, front, front), so the next one in the list is not always on the other side. Where
     * every camera faces the same way, the toggle steps to the next one instead.
     */
    private int cameraAcross() {
        int numberOfCameras = Camera.getNumberOfCameras();
        int activeCamera = getActiveCamera();
        if (activeCamera == INVALID_CAMERA_ID) {
            return INVALID_CAMERA_ID;
        }
        Camera.CameraInfo active = new Camera.CameraInfo();
        Camera.getCameraInfo(activeCamera, active);
        for (int i = 0; i < numberOfCameras; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing != active.facing) {
                return i;
            }
        }
        return (activeCamera + 1) % numberOfCameras;
    }

    @Override
    public void setLensFacing(CameraView.LensFacing lensFacing) {
        if (lensFacing == CameraView.LensFacing.EXTERNAL) {
            // The old camera API lists only the built-in cameras, so there is none to switch to,
            // and the camera in use stays open.
            Log.w(TAG, "The old camera API cannot open an external camera");
            return;
        }
        boolean shouldOpen = isOpenOrOpening();
        closeCarryingRecording();

        // Search for the properly facing camera
        int numberOfCameras = Camera.getNumberOfCameras();
        for (int i = 0; i < numberOfCameras; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if ((info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT && lensFacing.equals(CameraView.LensFacing.FRONT))
                    || (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK && lensFacing.equals(CameraView.LensFacing.BACK))) {
                mActiveCamera = i;
                break;
            }
        }

        if (shouldOpen) {
            open();
        }
    }

    /**
     * Closes the camera for a lens switch, leaving a recording drawn through GL running for the
     * next camera to carry on, where it can be.
     */
    @MainThread
    private void closeCarryingRecording() {
        // Only a recording with a recorder carries on: one still held for the camera to reopen
        // is failed by close(), as at any reopen.
        mCarryingRecording = mVideoRecorder != null && isLensSwitchWhileRecordingSupported();
        try {
            close();
        } finally {
            mCarryingRecording = false;
        }
    }

    /**
     * True from API 21 where GL runs and there is another camera: the camera then writes into a
     * renderer, which draws the recording into MediaRecorder's surface, and a switch points the
     * next camera at the same renderer. During a recording, while it is drawn that way and no
     * picture is being taken, which would keep the camera until it is in.
     *
     * <p>Before API 21 MediaRecorder takes its frames from the camera itself, and a recorder
     * holding one camera cannot be handed another, so a switch waits for the recording there.
     * This API records no slow motion or HDR, so neither decides it.</p>
     */
    @MainThread
    @Override
    public boolean isLensSwitchWhileRecordingSupported() {
        if (Build.VERSION.SDK_INT < 21 || mCamera == null || mEffect == null
                || Camera.getNumberOfCameras() < 2) {
            return false;
        }
        if (isRecording()) {
            return mRecordingThroughGl && mRecordedSize != null && !mTakingPicture
                    && mBurst == null;
        }
        return true;
    }

    /**
     * Whether the camera is open, is waiting to be tried again, or is waiting for the camera
     * closed before it to be released: either way the camera that replaces it opens in its place,
     * and a busy one is not tried again once it is replaced.
     */
    private boolean isOpenOrOpening() {
        return getView().isOpen() || mBusyRetry.isPending() || mOpenAfterRelease;
    }

    /** The camera draws into the view's texture until it is released, which is waited for. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Override
    protected void runOnceClosed(@NonNull Runnable closed) {
        LegacyCameraCloser.runOnceReleased(closed);
    }

    /**
     * True from API 30 where the device lists this view's camera and the one a view set to
     * {@code other} would open as a set that streams together. The old API opens the second
     * camera as it opens any, the camera service deciding, and a recording inset asks only for
     * its preview.
     */
    @MainThread
    @Override
    public boolean canPreviewBesideRecording(@NonNull CameraView.LensFacing other) {
        if (Build.VERSION.SDK_INT < 30 || other == CameraView.LensFacing.EXTERNAL) {
            return false;
        }
        int theirs = cameraFacing(other == CameraView.LensFacing.FRONT
                ? Camera.CameraInfo.CAMERA_FACING_FRONT : Camera.CameraInfo.CAMERA_FACING_BACK);
        int mine = getActiveCamera();
        if (theirs < 0 || theirs == mine) {
            return false;
        }
        // The old API numbers the cameras as camera2 names them, which is how this module's
        // cameras are recorded as open beside others' too.
        return Concurrency.streamTogether(getContext(), String.valueOf(mine), String.valueOf(theirs));
    }

    /** The first camera facing that way, as setLensFacing() picks it, or -1 if there is none. */
    private static int cameraFacing(int facing) {
        int numberOfCameras = Camera.getNumberOfCameras();
        for (int i = 0; i < numberOfCameras; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == facing) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Asks the camera service which cameras stream together. A class of its own, because a
     * class that catches CameraAccessException fails to load before API 19.
     */
    @RequiresApi(30)
    private static final class Concurrency {
        private Concurrency() {}

        /** Whether one of the device's concurrent sets holds both cameras. */
        static boolean streamTogether(@NonNull Context context, @NonNull String mine,
                @NonNull String theirs) {
            CameraManager manager =
                    (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                return false;
            }
            try {
                for (Set<String> set : manager.getConcurrentCameraIds()) {
                    if (set.contains(mine) && set.contains(theirs)) {
                        return true;
                    }
                }
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "Unable to ask which cameras can stream together", e);
            }
            return false;
        }
    }

    @Override
    public boolean hasFrontFacingCamera() {
        // Search for the front facing camera
        int numberOfCameras = Camera.getNumberOfCameras();
        for (int i = 0; i < numberOfCameras; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                return true;
            }
        }
        return false;
    }

    /** Which cameras the old API lists: only the built-in ones, never one plugged in. */
    @Override
    public boolean hasCamera(@NonNull CameraView.LensFacing lensFacing) {
        if (lensFacing == CameraView.LensFacing.EXTERNAL) {
            return false;
        }
        int facing = lensFacing == CameraView.LensFacing.FRONT
                ? Camera.CameraInfo.CAMERA_FACING_FRONT : Camera.CameraInfo.CAMERA_FACING_BACK;
        int numberOfCameras = Camera.getNumberOfCameras();
        for (int i = 0; i < numberOfCameras; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == facing) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean isUsingFrontFacingCamera() {
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(getActiveCamera(), info);
        return info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
    }

    @Override
    protected int getRelativeCameraOrientation() {
        return getRelativeCameraOrientation(true /* isPreview */);
    }

    /**
     * The turn without the front camera's mirroring taken off, as the other backends report it.
     * The preview's turn here is the one {@link Camera#setDisplayOrientation} takes, which for a
     * front camera runs the other way to make up for the mirror; mapped through it, a tap on a
     * front camera landed half a turn from the finger.
     */
    @Override
    protected int getAreaOrientation() {
        return getRelativeCameraOrientation(false /* isPreview */);
    }

    /**
     * The preview frame, which this API's areas span: they are relative to the field of view the
     * preview shows, zoom included, in the sensor's orientation.
     */
    @Nullable
    @Override
    protected RectF getAreaFrame() {
        Camera.Size size = mPreviewSize;
        return size == null ? null : new RectF(0, 0, size.width, size.height);
    }

    /**
     * The angle of view, which this API reports itself.
     *
     * <p>Camera.Parameters gives the angle for the lens wide open, with no account of zoom, so
     * the zoom this module has applied is taken off here to match what the preview is showing.
     * </p>
     */
    @Override
    public float getHorizontalFieldOfView() {
        return fieldOfView(true /* horizontal */);
    }

    @Override
    public float getVerticalFieldOfView() {
        return fieldOfView(false /* horizontal */);
    }

    @Nullable
    @Override
    protected LensGeometry getLensGeometry() {
        Camera camera = mCamera;
        if (camera == null) {
            return null;
        }
        Camera.Parameters parameters = camera.getParameters();
        return LensGeometry.ofViewAngles(parameters.getFocalLength(),
                parameters.getHorizontalViewAngle(), parameters.getVerticalViewAngle(),
                getZoomRatio());
    }

    private float fieldOfView(boolean horizontal) {
        Camera camera = mCamera;
        if (camera == null) {
            return 0f;
        }
        try {
            Camera.Parameters parameters = camera.getParameters();
            float full = horizontal
                    ? parameters.getHorizontalViewAngle() : parameters.getVerticalViewAngle();
            if (!parameters.isZoomSupported()) {
                return full;
            }
            List<Integer> ratios = parameters.getZoomRatios();
            int index = parameters.getZoom();
            if (ratios == null || index < 0 || index >= ratios.size()) {
                return full;
            }
            // getZoomRatios is in hundredths, so 100 is no zoom at all.
            return TransformMath.zoomedFieldOfViewDegrees(full, ratios.get(index) / 100f);
        } catch (RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Could not work out the field of view", error);
            return 0f;
        }
    }

    /**
     * False: this backend has no analysis surface to hand out.
     *
     * <p>The old Camera API delivers preview bytes to a callback, which the library's own readers
     * take as they are. An app's frame stream is fed from the same callback instead, as
     * {@link #isFrameStreamSupported} says.</p>
     */
    @Override
    public boolean isFrameAnalysisSupported() {
        return false;
    }

    /**
     * YUV frames, which are the preview callback's own: written into a stream's reader from API
     * 23, where an ImageWriter can, and handed over as planes below it. The library's own readers
     * keep taking the callback's bytes, which costs no copy.
     */
    @Override
    public boolean isFrameStreamSupported(@NonNull FrameStream.Params params) {
        return params.getImageFormat() == ImageFormat.YUV_420_888;
    }

    /**
     * Feeds a stream the camera's preview frames, from now if the camera is open and otherwise
     * from when it opens. It is kept across a lens switch, so the stream carries on.
     */
    @Override
    protected void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
        if (surfaceProvider instanceof FrameStream.FrameSurfaceProvider) {
            // A frame stream reads YUV, which a canvas can't paint: its frames are handed over.
            if (!mFrameFeeds.containsKey(surfaceProvider)) {
                mFrameFeeds.put(surfaceProvider,
                        new LegacyFrameFeed((FrameStream.FrameSurfaceProvider) surfaceProvider));
                installPreviewCallback();
            }
            return;
        }
        if (Build.VERSION.SDK_INT < 18) {
            // Painted streams feed encoders' surfaces, which arrived in API 18.
            return;
        }
        if (!mSurfaceProviders.containsKey(surfaceProvider)) {
            mSurfaceProviders.put(surfaceProvider, null);
        }
        if (mCamera != null && mPreviewSize != null) {
            startStream(surfaceProvider);
            installPreviewCallback();
        }
    }

    @Override
    protected void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
        if (mFrameFeeds.containsKey(surfaceProvider)) {
            detachSurface(surfaceProvider, () -> {});
            return;
        }
        boolean attached = mSurfaceProviders.containsKey(surfaceProvider);
        LegacySurfaceHolder surfaceHolder = mSurfaceProviders.remove(surfaceProvider);
        // Painted streams start from API 18, so there is nothing to close below it.
        if (surfaceHolder != null && Build.VERSION.SDK_INT >= 18) {
            surfaceHolder.close();
        }
        if (attached) {
            mStreamCallback = null;
            installPreviewCallback();
        }
    }

    /** Lets a frame stream close its surface only once its feed has stopped writing there. */
    @MainThread
    @Override
    protected void detachSurface(@NonNull VideoRecorder.SurfaceProvider surfaceProvider,
            @NonNull Runnable released) {
        LegacyFrameFeed feed = mFrameFeeds.remove(surfaceProvider);
        if (feed == null) {
            super.detachSurface(surfaceProvider, released);
            return;
        }
        installPreviewCallback();
        feed.close(released);
    }

    /**
     * Feeds the attached streams from the camera just opened, as after a lens switch, before its
     * preview callback goes on.
     */
    private void restartStreams() {
        if (Build.VERSION.SDK_INT < 18 || mCamera == null || mPreviewSize == null) {
            return;
        }
        for (VideoRecorder.SurfaceProvider surfaceProvider
                : new ArrayList<>(mSurfaceProviders.keySet())) {
            startStream(surfaceProvider);
        }
    }

    /**
     * Draws the open camera's preview frames into a stream.
     *
     * <p>A stream is set up for the frames of the camera it started on, and its receiver shows
     * them turned and mirrored as that camera's are. So a stream that started on another lens
     * keeps the surface it has, which is told the camera has started afresh, and each frame is
     * drawn turned, mirrored and scaled to show there as the new lens would show it.</p>
     */
    @RequiresApi(18)
    private void startStream(@NonNull VideoRecorder.SurfaceProvider surfaceProvider) {
        Camera.Size size = mPreviewSize;
        if (size == null) {
            return;
        }
        int orientation = getSensorOrientation();
        boolean front = isUsingFrontFacingCamera();
        LegacySurfaceHolder holder = mSurfaceProviders.get(surfaceProvider);
        if (holder == null) {
            holder = new LegacySurfaceHolder(getContext(), surfaceProvider, size.width,
                    size.height, orientation, front);
            mSurfaceProviders.put(surfaceProvider, holder);
        } else {
            holder.renew();
        }
        Matrix matrix = StreamFrames.toStream(size.width, size.height, orientation, front,
                holder.getWidth(), holder.getHeight(), holder.getCameraOrientation(),
                holder.isUsingFrontFacingCamera());
        boolean asWritten = matrix.isIdentity();
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        LegacySurfaceHolder target = holder;
        mStreamCallback = (data, camera) -> {
            Canvas canvas = target.lockCanvas();
            if (!asWritten) {
                canvas.drawColor(Color.BLACK);
            }
            canvas.drawBitmap(toBitmap(data, camera), matrix, paint);
            target.unlockCanvasAndPost(canvas);
        };
    }

    /**
     * Scans the preview frames for barcodes, from the camera's own callback as a sweep reads them.
     * A surface painted with them cannot be scanned: ML Kit aborts reading its planes.
     *
     * @return whether scanning started. False below API 21, and where ML Kit cannot scan.
     */
    @MainThread
    @Override
    protected boolean startBarcodeScanner(CameraView.BarcodeDetectorListener listener,
            @Barcode.Format int format, @Barcode.Format int... formats) {
        if (Build.VERSION.SDK_INT < 21 || listener == null || mBarcodeScanner != null) {
            return false;
        }
        PreviewBarcodeScanner scanner;
        try {
            scanner = new PreviewBarcodeScanner(listener, format, formats);
        } catch (RuntimeException | LinkageError error) {
            // Building the client is what reaches for ML Kit's model.
            Log.w(TAG, "Barcode scanning is unavailable on this device", error);
            return false;
        }
        mBarcodeScanner = scanner;
        setPreviewFrameListener(scanner);
        return true;
    }

    @MainThread
    @Override
    protected void stopBarcodeScanner() {
        Object scanner = mBarcodeScanner;
        if (scanner == null || Build.VERSION.SDK_INT < 21) {
            return;
        }
        mBarcodeScanner = null;
        setPreviewFrameListener(null);
        ((PreviewBarcodeScanner) scanner).close();
    }

    /**
     * Delivers preview frames to a sweep. The camera's own callback is the only way to read its
     * frames, and a stream may want them at the same time, so both are fed from one callback.
     */
    @Override
    protected boolean setPreviewFrameListener(@Nullable PreviewFrameListener listener) {
        mPreviewFrameListener = listener;
        installPreviewCallback();
        return true;
    }

    /**
     * Puts the one preview callback the camera allows on it, feeding whichever of the stream, the
     * sweep and the motion photo encoder want frames, or takes it off when none does.
     */
    private void installPreviewCallback() {
        Camera camera = mCamera;
        Camera.Size size = mPreviewSize;
        if (camera == null) {
            return;
        }
        Camera.PreviewCallback stream = mStreamCallback;
        PreviewFrameListener frames = mPreviewFrameListener;
        List<LegacyFrameFeed> feeds = new ArrayList<>(mFrameFeeds.values());
        // A stream takes the clip's place, as it does on every other backend.
        Object motion = Build.VERSION.SDK_INT >= 21 && size != null && stream == null
                ? getMotionPhotoRecorder() : null;
        // Setting a callback without buffers empties the camera's queue of them, so each set of
        // buffers starts from none: what a recording or a reconnect did to the last is not known.
        LegacyCallbackBuffers previous = mCallbackBuffers;
        mCallbackBuffers = null;
        if (previous != null) {
            previous.retire();
        }
        camera.setPreviewCallback(null);
        if (stream == null && (frames == null || size == null) && motion == null
                && (feeds.isEmpty() || size == null)) {
            return;
        }
        int bytes = previewFrameBytes(camera, size);
        if (bytes <= 0) {
            Log.w(TAG, "The camera would not say how large its preview frames are");
            return;
        }
        int rotation = getSensorOrientation();
        // A clip is turned and mirrored as the picture is, which is from the sensor's orientation
        // to the display's, and not as the preview is drawn.
        int pictureRotation = getRelativeCameraOrientation(false /* isPreview */);
        boolean frontFacing = isUsingFrontFacingCamera();
        LegacyCallbackBuffers buffers =
                new LegacyCallbackBuffers(camera, bytes, mHandler, owned -> mCamera == owned);
        mCallbackBuffers = buffers;
        camera.setPreviewCallbackWithBuffer((data, source) -> {
            LegacyCallbackBuffers.Frame frame = buffers.onFrame(data);
            // A frame smaller than the size the readers are told of is one from before the
            // size changed, which they would read past the end of.
            boolean whole = data != null
                    && (size == null || data.length >= size.width * size.height * 3 / 2);
            try {
                if (frames != null && size != null && whole) {
                    // NV21 is what every camera produces unless told otherwise, and nothing here
                    // tells it otherwise.
                    frames.onPreviewFrame(data, size.width, size.height, rotation, frontFacing,
                            frame.hold());
                }
                if (motion != null && whole && Build.VERSION.SDK_INT >= 21) {
                    ((MotionPhotoRecorder) motion).queueFrame(data, size.width, size.height,
                            pictureRotation, frontFacing, frame.hold());
                }
                if (stream != null && data != null) {
                    stream.onPreviewFrame(data, source);
                }
                if (size != null && whole && !feeds.isEmpty()) {
                    // One time for every stream, which is also how analysis counts the frames.
                    long timestampNanos = LegacyFrameFeed.bootNanos();
                    onFrameCaptured(timestampNanos);
                    for (LegacyFrameFeed feed : feeds) {
                        feed.onPreviewFrame(data, size.width, size.height, rotation, frontFacing,
                                timestampNanos, frame.hold());
                    }
                }
            } finally {
                frame.release();
            }
        });
        buffers.start();
    }

    /**
     * How many bytes one preview frame takes, as {@link Camera#addCallbackBuffer} says to work it
     * out: from the preview's size and format. The size the module set is used where there is one,
     * which saves asking the camera.
     *
     * @return the bytes, or 0 where the camera would not say
     */
    private static int previewFrameBytes(@NonNull Camera camera, @Nullable Camera.Size size) {
        if (size != null) {
            return size.width * size.height * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
        }
        try {
            Camera.Parameters parameters = camera.getParameters();
            Camera.Size preview = parameters.getPreviewSize();
            return preview.width * preview.height
                    * ImageFormat.getBitsPerPixel(parameters.getPreviewFormat()) / 8;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * Whether this camera can take motion photos: from API 21, on a device with an encoder that
     * takes the preview's frames as they are copied in, since the old API has no surface to give
     * one.
     */
    @Override
    public boolean isMotionPhotoSupported() {
        return Build.VERSION.SDK_INT >= 21 && MotionPhotoRecorder.isByteInputSupported();
    }

    @Override
    protected void onMotionPhotoChanged() {
        installPreviewCallback();
    }

    private Bitmap toBitmap(byte[] data, Camera camera) {
        Camera.Parameters parameters = camera.getParameters();
        int width = parameters.getPreviewSize().width;
        int height = parameters.getPreviewSize().height;

        YuvImage yuv = new YuvImage(data, parameters.getPreviewFormat(), width, height, null);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        yuv.compressToJpeg(new Rect(0, 0, width, height), 50, out);

        byte[] bytes = out.toByteArray();
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
    }

    private int getRelativeCameraOrientation(boolean isPreview) {
        return getRelativeImageOrientation(getDisplayRotation(), getSensorOrientation(), isUsingFrontFacingCamera(), isPreview);
    }

    @Override
    protected int getSensorOrientation() {
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(getActiveCamera(), info);
        return info.orientation;
    }

    private int getActiveCamera() {
        if (mActiveCamera != INVALID_CAMERA_ID) {
            return mActiveCamera;
        }

        int numberOfCameras = Camera.getNumberOfCameras();
        if (numberOfCameras == 0) {
            return INVALID_CAMERA_ID;
        }

        for (int i = 0; i < numberOfCameras; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                mActiveCamera = i;
                return mActiveCamera;
            }
        }

        mActiveCamera = 0;
        return mActiveCamera;
    }

    private int getPreviewWidth() {
        if (mPreviewSize == null) {
            return 0;
        }

        return mPreviewSize.width;
    }

    private int getPreviewHeight() {
        if (mPreviewSize == null) {
            return 0;
        }

        return mPreviewSize.height;
    }

    /**
     * The preview size for a view of the given size: the smallest listed size that covers it.
     *
     * <p>The view is compared as it stands first, so wherever a size covers it that way, the
     * choice is the one this always made. Where none does, a size in the sensor's shape is taken:
     * the smallest that covers the view in the sensor's orientation, which the camera lists its
     * sizes in, or else the largest. Some cameras fill a stream of another shape with the whole
     * sensor squeezed, or crop it otherwise than its metering areas assume, while one in the
     * sensor's shape shows what the areas cover; centred in the view, it shows as much of the
     * scene as any other. Only a camera with no size in the sensor's shape takes the size closest
     * to the view's, the largest of those equally close.</p>
     *
     * @param pictures the picture sizes, the largest of which has the sensor's shape
     * @param turned whether the preview is turned a quarter turn to reach the display
     */
    private static Camera.Size chooseOptimalPreviewSize(List<Camera.Size> choices,
            @Nullable List<Camera.Size> pictures, int width, int height, boolean turned) {
        if (DEBUG) {
            Log.d(TAG, String.format("Initializing PreviewSurface with width=%s and height=%s", width, height));
        }
        Camera.Size covering = smallestCovering(choices, width, height);
        if (covering != null) {
            return covering;
        }
        int frameWidth = turned ? height : width;
        int frameHeight = turned ? width : height;
        List<Camera.Size> shaped = inSensorShape(choices, pictures);
        if (!shaped.isEmpty()) {
            covering = smallestCovering(shaped, frameWidth, frameHeight);
            return covering != null ? covering : Collections.max(shaped, new CompareSizesByArea());
        }
        Log.w(TAG, "No preview size has the sensor's shape; taking the closest to the view's");
        return closestInShape(choices, frameWidth, frameHeight);
    }

    /** The sizes in the shape of the largest picture size, which is the sensor's. */
    private static List<Camera.Size> inSensorShape(List<Camera.Size> choices,
            @Nullable List<Camera.Size> pictures) {
        List<Camera.Size> shaped = new ArrayList<>();
        if (pictures == null || pictures.isEmpty()) {
            return shaped;
        }
        Camera.Size sensor = Collections.max(pictures, new CompareSizesByArea());
        for (Camera.Size option : choices) {
            // Within 1%, since a sensor's full size can be a few pixels off its shape: a Pixel 6
            // Pro's 4080x3072 is 4:3 to 0.4%. This is |w / h - sensor.w / sensor.h| <= 0.01,
            // multiplied through by 100 * h * sensor.h.
            long distance = Math.abs(
                    (long) option.width * sensor.height - (long) option.height * sensor.width);
            if (100 * distance <= (long) option.height * sensor.height) {
                shaped.add(option);
            }
        }
        return shaped;
    }

    /** The smallest size at least as wide and as tall as given, or null when none is. */
    @Nullable
    private static Camera.Size smallestCovering(List<Camera.Size> choices, int width, int height) {
        List<Camera.Size> bigEnough = new ArrayList<>();
        for (Camera.Size option : choices) {
            if (option.width >= width && option.height >= height) {
                bigEnough.add(option);
            }
        }
        return bigEnough.isEmpty() ? null : Collections.min(bigEnough, new CompareSizesByArea());
    }

    /**
     * The size whose shape is closest to the given one's, the largest of those equally close. The
     * shapes are compared in whole numbers, so sizes of exactly the same shape tie.
     */
    private static Camera.Size closestInShape(List<Camera.Size> choices, int width, int height) {
        Comparator<Camera.Size> byArea = new CompareSizesByArea();
        Camera.Size best = choices.get(0);
        for (Camera.Size option : choices) {
            // Each is |w / h - width / height|, multiplied through by option.h * best.h * height.
            long distance = Math.abs((long) option.width * height - (long) option.height * width)
                    * best.height;
            long bestDistance = Math.abs((long) best.width * height - (long) best.height * width)
                    * option.height;
            if (distance < bestDistance
                    || (distance == bestDistance && byArea.compare(option, best) > 0)) {
                best = option;
            }
        }
        return best;
    }

    private static class CompareSizesByArea implements Comparator<Camera.Size> {
        @Override
        public int compare(Camera.Size lhs, Camera.Size rhs) {
            // We cast here to ensure the multiplications won't overflow
            return Long.signum((long) lhs.width * lhs.height -
                    (long) rhs.width * rhs.height);
        }
    }
}
