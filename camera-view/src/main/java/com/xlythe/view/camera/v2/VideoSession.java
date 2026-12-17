package com.xlythe.view.camera.v2;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.location.Location;
import android.media.AudioDeviceInfo;
import android.media.CamcorderProfile;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraErrors;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.MicrophoneDirections;
import com.xlythe.view.camera.SlowMotion;
import com.xlythe.view.camera.VideoFormats;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.GlMath;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.TimeLapse;
import com.xlythe.view.camera.stream.VideoRecorder;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.VisibleForTesting;

import static com.xlythe.view.camera.ICameraModule.DEBUG;
import static com.xlythe.view.camera.ICameraModule.TAG;

@RequiresApi(21)
class VideoSession extends PictureSession {
    /** Floor for a rescaled bit rate, below which even a small frame looks broken. */
    private static final int MIN_VIDEO_BIT_RATE = 64_000;
    /** Ceiling for a rescaled bit rate, so a 4K profile cannot run away on an odd device. */
    private static final int MAX_VIDEO_BIT_RATE = 100_000_000;

    /**
     * The VideoSurface must always check CamcorderProfile to see if the outputs supported by the
     * camera are also supported by MediaRecorder. Bizarre as it sounds,
     * getOutputSizes(MediaRecorder.class) doesn't actually care if MediaRecorder supports the
     * sizes it gives back. Because MediaRecorder is always (at most) limited to 4k recording, that
     * is our max video size.
     */
    private final VideoSurface mVideoSurface;

    /** Whether this session carries a still output alongside the recording. */
    private final boolean mSnapshotSupported;

    /**
     * The stream attached when the recording started, carried beside it as CameraX carries one,
     * or null. Frame analysis and a replaced background read their frames from a stream, so
     * leaving it out froze both for as long as the recording ran.
     */
    @Nullable
    private final StreamSession.StreamSurface mStreamSurface;

    /** Where the camera writes the stream's frames, asked of the stream once it has a size. */
    @Nullable
    private Surface mStreamTarget;

    /**
     * Whether the requests still fill the stream. A stream detached mid-recording is left out of
     * the requests rather than the session, since rebuilding the session would end the recording.
     */
    private boolean mFeedsStream;

    /** Run once no request fills the stream any more, for the detach waiting on that, or null. */
    @Nullable
    private Runnable mStreamReleased;

    /** Tags the requests built without the stream, so their results say the camera let it go. */
    private static final Object WITHOUT_STREAM = new Object();

    /**
     * Whether this session is being closed for one built in its place, to record the same file
     * with less beside it, so the recording it never started is not reported as failed.
     */
    private boolean mRetrying;

    /**
     * Whether the recorder could not be prepared. That failure has been reported, so closing
     * reports nothing more.
     */
    private boolean mPrepareFailed;

    /** What a slow-motion recording is made at, or null for an ordinary recording. */
    @Nullable
    private final HighSpeed mHighSpeed;

    /**
     * The recording this session took over from the camera before a lens switch, still running,
     * or null for a session that set up a recording of its own.
     */
    @Nullable
    private final Carried mCarried;

    /**
     * Whether this session handed its recording on to the next camera's session, so closing it
     * leaves the recorder, and whatever draws into it, running.
     */
    private boolean mHandedOn;

    /**
     * Whether the renderer drawing the recording has the recorder as an output already: true from
     * the moment one is added, and for a carried recording that a renderer was drawing.
     */
    private boolean mRecorderDrawn;

    /**
     * The size this camera writes a carried recording's frames at, which the renderer turns into
     * the file's; null for a recording this session set up.
     */
    @Nullable
    private Size mCarriedInputSize;

    VideoSession(Camera2Module camera2Module, File file) {
        this(camera2Module, file, null, null);
    }

    /** @param highSpeed what to record slow motion at, or null to record normally */
    VideoSession(Camera2Module camera2Module, File file, @Nullable HighSpeed highSpeed) {
        this(camera2Module, file, null, highSpeed);
    }

    /**
     * @param stream the stream attached when the recording started, to carry beside it, or null
     * @param highSpeed what to record slow motion at, or null to record normally. A high-speed
     *     session has room for nothing but the preview and the recorder, so it carries no stream.
     */
    VideoSession(Camera2Module camera2Module, File file,
            @Nullable VideoRecorder.SurfaceProvider stream, @Nullable HighSpeed highSpeed) {
        super(camera2Module);
        mHighSpeed = highSpeed;
        mCarried = null;
        mVideoSurface = new VideoSurface(camera2Module, file, getPreviewSurface(), highSpeed);
        mSnapshotSupported = highSpeed == null && camera2Module.isRecordingSnapshotSupported();
        if (highSpeed != null) {
            // A high-speed session takes its surfaces only at the size published for it, the
            // preview's included.
            requirePreviewSize(highSpeed.mSize);
        }
        VideoRecorder.SurfaceProvider carried = highSpeed == null ? stream : null;
        mStreamSurface = carried == null
                ? null : new StreamSession.StreamSurface(camera2Module, carried, getPreviewSurface());
        mFeedsStream = carried != null;
    }

    /**
     * A session that takes over a recording another camera's session handed on, for the camera
     * a lens switch opened: it records on into the same file, drawn through a renderer that turns
     * this camera's frames to the file's tag and mirrors them as this camera's preview.
     *
     * @param stream the stream to carry beside the recording, or null
     */
    VideoSession(@NonNull Camera2Module camera2Module, @NonNull Carried carried,
            @Nullable VideoRecorder.SurfaceProvider stream) {
        super(camera2Module);
        mHighSpeed = null;
        mCarried = carried;
        mVideoSurface = carried.mRecorder;
        mSnapshotSupported = camera2Module.isRecordingSnapshotSupported();
        mStreamSurface = stream == null
                ? null : new StreamSession.StreamSurface(camera2Module, stream, getPreviewSurface());
        mFeedsStream = stream != null;
        if (carried.mRenderer == null) {
            mPath = RecordingPath.CAMERA;
        } else if (carried.mOwnRenderer) {
            mPath = RecordingPath.RECORDING_RENDERER;
            mRecordingRenderer = carried.mRenderer;
        } else {
            mPath = RecordingPath.EFFECT;
        }
        mRecorderDrawn = carried.mDrawing;
    }

    /**
     * A recording on its way from one session to the next, through a lens switch or a stream
     * joining it: the recorder, still running, and the renderer that draws into it, if any.
     */
    static final class Carried {
        /** The recorder, started, which the next session's frames go into. */
        @NonNull
        final VideoSurface mRecorder;
        /**
         * The renderer that draws into the recorder: one of the recording's own, or the effect.
         * One is started for a recording the camera wrote straight into the recorder, since the
         * next camera's frames have to be turned to the file's tag. Null for one the same camera
         * goes on writing straight into the recorder.
         */
        @Nullable
        final FrameRenderThread mRenderer;
        /** Whether {@link #mRenderer} is the recording's own, rather than the effect. */
        final boolean mOwnRenderer;
        /** Whether {@link #mRenderer} has the recorder as an output already. */
        final boolean mDrawing;

        Carried(@NonNull VideoSurface recorder, @Nullable FrameRenderThread renderer,
                boolean ownRenderer, boolean drawing) {
            mRecorder = recorder;
            mRenderer = renderer;
            mOwnRenderer = ownRenderer;
            mDrawing = drawing;
        }
    }

    /**
     * Whether this session's recording can be handed on to another camera's session: it has
     * started and is not stopping, it is at an ordinary rate, it is SDR or drawn in HLG into an
     * {@link HlgRecorder}, and GL runs to turn the next camera's frames to its tag. A slow-motion
     * recording runs in a session that has room for nothing between the camera and the recorder,
     * and the other lens rarely records at that rate at all. An HDR recording the camera writes
     * straight into MediaRecorder stays: GL's frames would reach that file as BT.601 (see
     * {@link HlgRecorder}).
     */
    @MainThread
    boolean canHandOn() {
        return canHandOn(false);
    }

    /**
     * {@link #canHandOn}, for a session of the same camera when {@code thisCamera}: one the camera
     * writes straight into the recorder goes on that way, so it needs no GL.
     */
    @MainThread
    private boolean canHandOn(boolean thisCamera) {
        return !mHandedOn && mHighSpeed == null && mVideoSurface.mIsInitialized
                && mVideoSurface.isRecording() && !mVideoSurface.mStopped
                && (!mVideoSurface.mHdr || mVideoSurface.mHlgRecorder != null)
                && (mPath != RecordingPath.CAMERA || thisCamera || getModule().isGlAvailable());
    }

    /**
     * Hands the running recording on to another session of this same camera, one built with a
     * stream beside it. A recording the camera writes straight into the recorder goes on being
     * written that way, so the recorder keeps taking the buffers it was set up from: switched to
     * a renderer's mid-recording, a Galaxy S25 Ultra's recorder takes them and writes none into
     * the file. One a renderer draws goes on being drawn by it, as through a lens switch.
     *
     * @return the recording, or null where it cannot be handed on
     */
    @MainThread
    @Nullable
    Carried handOnRecordingToThisCamera() {
        if (mPath != RecordingPath.CAMERA) {
            return handOnRecording();
        }
        if (!canHandOn(true)) {
            return null;
        }
        mHandedOn = true;
        return new Carried(mVideoSurface, null, false, false);
    }

    /**
     * Hands the running recording on, for the session the next camera opens with. A recording
     * the camera wrote straight into the recorder gets a renderer now, before the camera closes,
     * so a device where GL will not start keeps recording here instead. Closing this session
     * afterwards leaves the recording running.
     *
     * @return the recording, or null where it cannot be handed on
     */
    @MainThread
    @Nullable
    Carried handOnRecording() {
        if (!canHandOn()) {
            return null;
        }
        Carried carried;
        if (mRecordingRenderer != null) {
            carried = new Carried(mVideoSurface, mRecordingRenderer, true, mRecorderDrawn);
        } else if (mPath == RecordingPath.EFFECT && getModule().getEffect() != null) {
            carried = new Carried(mVideoSurface, getModule().getEffect(), false, mRecorderDrawn);
        } else {
            FrameRenderThread renderer = getModule().startRecordingRenderer();
            if (renderer == null) {
                return null;
            }
            if (renderer.getInputSurfaceTexture() == null) {
                renderer.stop();
                return null;
            }
            carried = new Carried(mVideoSurface, renderer, true, false);
        }
        mHandedOn = true;
        mRecordingRenderer = null;
        return carried;
    }

    /** Whether this session took its recording over from another camera's session. */
    boolean isCarried() {
        return mCarried != null;
    }

    /** Whether the requests fill this stream, which they do until it is detached. */
    @MainThread
    boolean feedsStream(@NonNull VideoRecorder.SurfaceProvider stream) {
        return mFeedsStream && mStreamSurface != null && mStreamSurface.mSurfaceProvider == stream;
    }

    /** Whether the recorder could not be prepared, a failure already reported. */
    boolean failedToPrepare() {
        return mPrepareFailed;
    }

    /** Whether this session was built to carry a stream beside the recording. */
    boolean carriesStream() {
        return mStreamSurface != null;
    }

    /** The stream this session was built to carry beside the recording, or null. */
    @MainThread
    @Nullable
    VideoRecorder.SurfaceProvider getStream() {
        return mStreamSurface == null ? null : mStreamSurface.mSurfaceProvider;
    }

    /** A recording keeps the lens's shifts beside the gyroscope, so it always asks for them. */
    @Override
    boolean asksForOisData() {
        return true;
    }

    @Override
    boolean feedsFrameStream() {
        return mStreamSurface != null
                && mStreamSurface.mSurfaceProvider instanceof FrameStream.FrameSurfaceProvider;
    }

    /**
     * Stops filling the stream without stopping the recording, then runs {@code released} once a
     * frame has been captured without it, which is when its owner may close it. Without a
     * configured session nothing is filling it, so that is at once.
     */
    @MainThread
    void stopFeedingStream(@Nullable CameraDevice device, @Nullable CameraCaptureSession session,
            @NonNull Runnable released) {
        mFeedsStream = false;
        Runnable earlier = mStreamReleased;
        mStreamReleased = released;
        if (earlier != null) {
            earlier.run();
        }
        if (device == null || session == null || !mVideoSurface.mIsInitialized) {
            releaseStream();
            return;
        }
        try {
            setRepeating(session, createCaptureRequest(device), recordingCallback(true));
        } catch (CameraAccessException | RuntimeException error) {
            // A session that can no longer be asked is not filling anything either.
            Log.w(TAG, "Unable to leave the stream out of the recording's requests", error);
            releaseStream();
        }
    }

    /** Runs the detach waiting for the camera to let the stream go, if one is. */
    @MainThread
    private void releaseStream() {
        Runnable released = mStreamReleased;
        mStreamReleased = null;
        if (released != null) {
            released.run();
        }
    }

    /**
     * The size and frame rate range a slow-motion recording is made at, both as the camera
     * published them: a constrained high-speed session refuses any other.
     */
    static final class HighSpeed {
        /** The size of the preview and the recording alike. */
        @NonNull
        final Size mSize;
        /**
         * The range the camera is asked to hold: ending at the frame rate recorded at, or at a
         * whole multiple of it for a recording that keeps one of the camera's frames in so many.
         */
        @NonNull
        final Range<Integer> mFrameRateRange;
        /** How many frames a second of capture the recording keeps. */
        private final int mFrameRate;

        HighSpeed(@NonNull Size size, @NonNull Range<Integer> frameRateRange) {
            this(size, frameRateRange, frameRateRange.getUpper());
        }

        /**
         * @param frameRate how many of the camera's frames a second the recording keeps, which
         *     divides the range's upper end
         */
        HighSpeed(@NonNull Size size, @NonNull Range<Integer> frameRateRange, int frameRate) {
            mSize = size;
            mFrameRateRange = frameRateRange;
            mFrameRate = frameRate;
        }

        /** How many frames a second of capture the recording keeps. */
        int getFrameRate() {
            return mFrameRate;
        }

        /** Whether the camera runs faster than the recording keeps, so frames are dropped. */
        boolean dropsFrames() {
            return mFrameRateRange.getUpper() > mFrameRate;
        }
    }

    @Override
    public boolean isHighSpeed() {
        return mHighSpeed != null;
    }

    /**
     * Whether a picture can be taken while this session is recording.
     *
     * <p>Camera2 guarantees a preview, a recording and a still together from LIMITED hardware
     * upwards - it is the combination every camera app's video-snapshot button uses - but only
     * with the still no larger than the recording, which is what {@link #maxPictureSize} says.
     * A LEGACY camera has no such guarantee, so it records without one rather than risking a
     * session it cannot configure. A slow-motion session takes no still at all.</p>
     */
    @Override
    protected boolean hasStillCapture() {
        // Beside another camera the recording is the one output there is room for.
        return mSnapshotSupported && !getModule().isBesideOtherCameras();
    }

    @Nullable
    @Override
    protected Size maxPictureSize() {
        if (mCarriedInputSize != null) {
            return mCarriedInputSize;
        }
        return mVideoSurface.mIsInitialized
                ? new Size(mVideoSurface.getWidth(), mVideoSurface.getHeight())
                : null;
    }

    @Override
    protected boolean allowsUltraHdr() {
        return false;
    }

    // A constrained high-speed session names no dynamic range, so slow motion records and frames
    // SDR whatever the module asks for.
    @Override
    protected boolean recordsHdr() {
        return mHighSpeed == null && getModule().recordsHdr();
    }

    @Override
    protected boolean framesHdr() {
        return mHighSpeed == null && super.framesHdr();
    }

    @Override
    public long getDynamicRangeProfile(@NonNull Surface surface) {
        if (mVideoSurface.mIsInitialized && mVideoSurface.mHdr
                && surface == mVideoSurface.getSurface()) {
            return getPreviewSurfaceProfile();
        }
        if (Build.VERSION.SDK_INT >= 34 && surface == mRecordingInput && drawsOwnHlg()) {
            // The renderer converts HLG alone; a camera that streams the preview in another
            // range, or in none, writes it SDR, which the renderer moves into HLG.
            return getPreviewSurfaceProfile() == DynamicRangeProfiles.HLG10
                    ? DynamicRangeProfiles.HLG10 : Camera2Module.STANDARD_PROFILE;
        }
        return super.getDynamicRangeProfile(surface);
    }

    /** Whether this session's own renderer draws the recording in HLG into an HlgRecorder. */
    private boolean drawsOwnHlg() {
        return mPath == RecordingPath.RECORDING_RENDERER && mVideoSurface.mHlgRecorder != null;
    }

    /**
     * A renderer's input is a SurfaceTexture, which a camera tunes as one more preview unless it
     * is told the stream is a recording's: the Galaxy S25 Ultra wrote a 1080p recording drawn
     * from one about a fifth larger than one it wrote into the recorder itself. The recorder's
     * own surface says so through its usage.
     */
    @MainThread
    @Override
    public long getStreamUseCase(@NonNull Surface surface) {
        if (mPath == RecordingPath.RECORDING_RENDERER && surface == mRecordingInput) {
            return Camera2Module.VIDEO_RECORD_STREAM_USE_CASE;
        }
        return super.getStreamUseCase(surface);
    }

    /** The profile the preview streams in, which an HDR recording shares. */
    private long getPreviewSurfaceProfile() {
        return super.getDynamicRangeProfile(getPreviewSurface().getSurface());
    }

    @Override
    protected boolean allowsRaw() {
        return false;
    }

    @Override
    protected boolean allowsMaximumResolution() {
        return false;
    }

    @Override
    protected boolean allowsMotionPhoto() {
        return false;
    }

    @Override
    @SuppressLint({"WrongThread", "ThreadConstraint"})
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    protected void onPreviewInitialized(@NonNull StreamConfigurationMap map)
            throws CameraAccessException {
        if (mCarried != null) {
            if (mCarried.mRenderer != null) {
                takeOverRecording(map);
            }
            // Otherwise this camera goes on writing straight into the recorder, at the size the
            // recorder was set up for.
            if (mStreamSurface != null) {
                mStreamSurface.initialize(map);
                mStreamTarget = mStreamSurface.getSurface();
            }
            return;
        }
        // Settled before the recorder is set up, because a time-lapse the camera writes straight
        // into the recorder is one the recorder has to keep the frames of itself, and a recording
        // cut to the view's shape is one a renderer draws at a size the camera does not list.
        FrameRenderThread renderer = chooseRecordingPath(
                mVideoSurface.viewShapedCrop(mVideoSurface.chooseCameraSize(map)) != null);
        mVideoSurface.mWrittenByCamera = mPath == RecordingPath.CAMERA;
        mVideoSurface.initialize(map);
        if (!mVideoSurface.mIsInitialized) {
            stopRecordingRenderer();
            mPrepareFailed = true;
            onVideoFailed(getModule().recordingError("Could not prepare the recorder",
                    mVideoSurface.mFile, mVideoSurface.mInitError));
            throw new CameraAccessException(CameraAccessException.CAMERA_ERROR);
        }
        // After the recorder has a size, which is what the renderer has to be told.
        attachRecorderToRenderer(renderer);
        if (mStreamSurface != null) {
            mStreamSurface.initialize(map);
            mStreamTarget = mStreamSurface.getSurface();
        }
    }

    private CaptureRequest createCaptureRequest(@NonNull CameraDevice device) throws CameraAccessException {
        if (mHighSpeed != null) {
            return createHighSpeedRequest(device, mHighSpeed);
        }
        return newRecordingRequest(device).build();
    }

    /** A high-speed session takes requests only in bursts, so it sends no one-off trigger. */
    @Nullable
    @Override
    CaptureRequest.Builder newRepeatingRequestBuilder(@NonNull CameraDevice device)
            throws CameraAccessException {
        return mHighSpeed != null ? null : newRecordingRequest(device);
    }

    /** The recording's repeating request, to every output the recording feeds. */
    @NonNull
    private CaptureRequest.Builder newRecordingRequest(@NonNull CameraDevice device)
            throws CameraAccessException {
        CaptureRequest.Builder builder =
                newRecordingRequestBuilder(device, false /* namesRecordIntent */);
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        applyAeMode(builder, false /* withFlashStrategy */);
        // A recording's frames are shown at 30 a second, so none is exposed for longer.
        applyManualExposure(builder, THIRTIETH_NANOS);
        applyExposureCompensation(builder);
        applyManualFocus(builder);
        applyWhiteBalance(builder);
        applyExposureLock(builder);
        applyRegions(builder);
        applyZoom(builder);
        applyStabilization(builder);
        applyProcessing(builder);
        applyOisData(builder);
        applyFaceDetection(builder);
        int frameRate = mVideoSurface.getFrameRate();
        if (frameRate > 0 && mCarried != null
                && !getModule().getSupportedVideoFrameRates().contains(frameRate)) {
            // The rate was one the camera before held; this one runs at its own.
            frameRate = 0;
        }
        if (frameRate > 0) {
            // Held steady, rather than slowed in the dark, to the rate the file is written at.
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    new Range<>(frameRate, frameRate));
        } else {
            applyAeTargetFpsRange(builder);
        }
        builder.addTarget(getPreviewSurface().getSurface());
        Surface recording = cameraRecordingTarget();
        if (recording != null) {
            builder.addTarget(recording);
        }
        if (mStreamTarget != null && mFeedsStream) {
            builder.addTarget(mStreamTarget);
        } else if (mStreamTarget != null) {
            builder.setTag(WITHOUT_STREAM);
        }
        return builder;
    }

    /**
     * A slow-motion request: the frame rate range that runs the camera fast, and of the rest only
     * what a high-speed request takes - exposure, metering and zoom. The camera sets every other
     * control itself in this mode.
     */
    private CaptureRequest createHighSpeedRequest(@NonNull CameraDevice device,
            @NonNull HighSpeed highSpeed) throws CameraAccessException {
        CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, highSpeed.mFrameRateRange);
        applyExposureCompensation(builder);
        applyManualFocus(builder);
        applyWhiteBalance(builder);
        applyExposureLock(builder);
        applyRegions(builder);
        applyZoom(builder);
        builder.addTarget(getPreviewSurface().getSurface());
        builder.addTarget(mVideoSurface.getSurface());
        return builder.build();
    }

    /** Starts the repeating request, as a burst the camera builds for a high-speed session. */
    private void setRepeating(@NonNull CameraCaptureSession session,
            @NonNull CaptureRequest request,
            @Nullable CameraCaptureSession.CaptureCallback callback) throws CameraAccessException {
        if (mHighSpeed != null && Build.VERSION.SDK_INT >= 23) {
            HighSpeedCapture.setRepeatingBurst(session, request, callback, getHandler());
            return;
        }
        session.setRepeatingRequest(request, callback, getHandler());
    }

    @Override
    boolean feedsAnEncoder() {
        return true;
    }

    @Override
    public void onAvailable(@NonNull CameraDevice device, @NonNull CameraCaptureSession session) throws CameraAccessException {
        if (!mVideoSurface.mIsInitialized) {
            Log.w(TAG, "onAvailable failed. Not initialize.");
            return;
        }

        if (mCarried != null) {
            // Its recorder started on the camera before, and records on from this one's frames.
            setRepeating(session, createCaptureRequest(device), recordingCallback(false));
            getModule().onRecordingRunning(this);
            return;
        }
        mVideoSurface.mAwaitingRecording = true;
        setRepeating(session, createCaptureRequest(device), recordingCallback(true));
    }

    /**
     * What hears of each frame while recording: the module, of when each was captured, so the
     * camera's motion is timed from the first frame the recorder takes; whoever is watching for
     * faces; a detached stream, which goes on the first frame captured without it; and, when
     * asked, the recorder, which starts once the first frame is done.
     */
    @NonNull
    private CameraCaptureSession.CaptureCallback recordingCallback(boolean startsRecorder) {
        CameraCaptureSession.CaptureCallback faces = repeatingCallback();
        return new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureStarted(@NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request, long timestamp, long frameNumber) {
                getModule().onCameraFrame(timestamp);
            }

            @Override
            public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
                Long skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
                if (skew != null) {
                    getModule().onFrameReadout(skew);
                }
                if (startsRecorder && mVideoSurface.mAwaitingRecording) {
                    mVideoSurface.mAwaitingRecording = false;
                    mVideoSurface.startRecording();
                    if (mVideoSurface.isRecording()) {
                        getModule().onRecordingRunning(VideoSession.this);
                    }
                }
                if (request.getTag() == WITHOUT_STREAM) {
                    releaseStream();
                }
                // Recording does not stop whoever is watching for faces.
                if (faces != null) {
                    faces.onCaptureCompleted(session, request, result);
                }
            }

            @Override
            public void onCaptureFailed(@NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request, @NonNull CaptureFailure failure) {
                // A failed frame is over too, and it wrote nothing into the stream.
                if (request.getTag() == WITHOUT_STREAM) {
                    releaseStream();
                }
            }
        };
    }

    @Override
    public void onInvalidate(@NonNull CameraDevice device, @NonNull CameraCaptureSession session) throws CameraAccessException {
        if (!mVideoSurface.mIsInitialized) {
            Log.w(TAG, "onInvalidate failed. Not initialize.");
            return;
        }

        if (mVideoSurface.mAwaitingRecording) {
            Log.w(TAG, "Ignoring invalidate. Still waiting on capture completed.");
            return;
        }

        setRepeating(session, createCaptureRequest(device), recordingCallback(false));
    }

    /** A pre-flash would light the recording, so a snapshot is taken as the moment stands. */
    @Override
    protected boolean metersForFlash() {
        return false;
    }

    /**
     * The recording ends with the camera, even while the session stays open for a snapshot
     * whose shutter has fired.
     */
    @Override
    void onCameraClosing() {
        if (!mHandedOn) {
            mVideoSurface.stopRecording();
        }
    }

    @MainThread
    @Override
    public void close() {
        if (mHandedOn) {
            // The recording goes on in the next camera's session; only this camera's part goes.
            if (mRecordingInput != null) {
                mRecordingInput.release();
                mRecordingInput = null;
            }
            super.close();
            releaseStream();
            if (mStreamSurface != null) {
                mStreamSurface.close();
            }
            return;
        }
        if (mRecordingRenderer != null) {
            // Stopped rather than told to let go of the recorder, because it is this
            // recording's alone, and stopping waits until it has let go.
            stopRecordingRenderer();
        } else if (mPath == RecordingPath.EFFECT) {
            FrameRenderThread effect = getModule().getEffect();
            if (effect != null) {
                // Before the recorder stops, because the renderer is drawing into its surface.
                effect.removeOutput(mVideoSurface);
            }
        }
        if (mRecordingInput != null) {
            mRecordingInput.release();
            mRecordingInput = null;
        }
        mPath = RecordingPath.CAMERA;
        super.close();
        // The capture session is closed before this, so nothing fills the stream now.
        releaseStream();
        if (mStreamSurface != null) {
            mStreamSurface.close();
        }
        if (!mRetrying && !mPrepareFailed) {
            mVideoSurface.stopRecording();
        }
        mVideoSurface.close();
    }

    /** Closes this session for one that records the same file with less asked of the camera. */
    @MainThread
    void closeForRetry() {
        mRetrying = true;
        close();
    }

    /** Who fills the recorder's surface. */
    enum RecordingPath {
        /** The camera, which writes it in the sensor's orientation and never mirrors it. */
        CAMERA,
        /** The effect's renderer, from the stream it is already drawing the preview from. */
        EFFECT,
        /**
         * A renderer of the recording's own, there to mirror it like the preview, to keep the
         * frames a time-lapse keeps, to cut it to the view's shape, or to keep what the recorder
         * takes the same through a lens switch.
         */
        RECORDING_RENDERER
    }

    /**
     * Who fills the recorder, given what is running.
     *
     * <p>A front recording goes through GL even with nothing to draw, because its preview is
     * mirrored and an encoder ignores the mirror a camera asks for. So does a time-lapse, whose
     * renderer keeps one frame in many and stamps them to play back faster, and a recording cut
     * to the view's shape, since the camera writes only the sizes it lists.</p>
     *
     * <p>A back SDR recording with nothing to draw goes through GL as well. A lens switch hands
     * the recording to a renderer for the other camera, and the recorder would then take GL's
     * RGBA frames where it had taken the camera's YUV. Some encoders take the new frames and
     * write none of them: a Galaxy S25 Ultra's kept no video after the switch. Drawn from its
     * first frame, the recording never changes what the recorder takes. So does an HDR one
     * where its renderer draws HLG ({@link Camera2Module#drawsOwnHdrRecording}), into an
     * {@link HlgRecorder}, for the same reason. A back HDR recording GL can't draw in HLG stays
     * on the camera, as GL would draw it in 8 bits and it is never handed on. So does every
     * recording on a device where GL will not run.</p>
     *
     * @param cropped whether the recording is cut to the view's shape
     * @param hdr whether the recording is HDR that no renderer of its own draws in HLG
     */
    @NonNull
    @VisibleForTesting
    static RecordingPath recordingPath(boolean effectRunning, boolean frontFacing,
            boolean glAvailable, boolean timeLapse, boolean cropped, boolean hdr) {
        if (effectRunning) {
            return RecordingPath.EFFECT;
        }
        if (glAvailable && (frontFacing || timeLapse || cropped || !hdr)) {
            return RecordingPath.RECORDING_RENDERER;
        }
        return RecordingPath.CAMERA;
    }

    /**
     * Who is filling the recorder.
     *
     * <p>Decided in {@link #onPreviewInitialized} before the recorder is set up, because a
     * time-lapse is set up differently depending on who keeps its frames.</p>
     */
    @NonNull
    private RecordingPath mPath = RecordingPath.CAMERA;

    @NonNull
    @VisibleForTesting
    RecordingPath getRecordingPath() {
        return mPath;
    }

    /**
     * The renderer this recording has to itself, which is only there on the
     * {@link RecordingPath#RECORDING_RENDERER} path.
     *
     * <p>It draws the recording and nothing else. The preview and the still keep their own
     * streams straight from the camera, and the camera writes this renderer frames at the
     * recording's size rather than the preview's, so the file is no worse for the detour.</p>
     */
    @Nullable
    private FrameRenderThread mRecordingRenderer;

    /** The surface the camera writes into {@link #mRecordingRenderer}, in the recorder's place. */
    @Nullable
    private Surface mRecordingInput;

    @NonNull
    @Override
    public List<Surface> getSurfaces() {
        List<Surface> surfaces = super.getSurfaces();
        Surface recording = cameraRecordingTarget();
        if (recording != null) {
            surfaces.add(recording);
        }
        if (mStreamTarget != null) {
            surfaces.add(mStreamTarget);
        }
        return surfaces;
    }

    /**
     * The surface the camera writes the recording's frames into, or null when an effect draws
     * them from the preview stream it already has.
     */
    @Nullable
    private Surface cameraRecordingTarget() {
        switch (mPath) {
            case EFFECT:
                return null;
            case RECORDING_RENDERER:
                return mRecordingInput;
            case CAMERA:
            default:
                return mVideoSurface.getSurface();
        }
    }

    /**
     * Settles who fills the recorder, starting a renderer of the recording's own if that is who.
     *
     * @param cropped whether the recording is cut to the view's shape, which a renderer does
     * @return the renderer that draws the recording, or null when the camera writes it
     */
    @MainThread
    @Nullable
    private FrameRenderThread chooseRecordingPath(boolean cropped) {
        if (mHighSpeed != null) {
            // The camera writes a slow-motion recording itself: the session has room for nothing
            // between them, and the module refuses one from a front camera or while frames are
            // drawn.
            mPath = RecordingPath.CAMERA;
            return null;
        }
        Camera2Module module = getModule();
        FrameRenderThread effect = module.getEffect();
        boolean hdr = mVideoSurface.willRecordHdr();
        boolean hlg = hdr && effect == null && module.drawsOwnHdrRecording();
        boolean front = module.isUsingFrontFacingCamera();
        boolean timeLapse = mVideoSurface.mTimeLapseSpeed > 1;
        mPath = recordingPath(effect != null, front, module.isGlAvailable(), timeLapse, cropped,
                hdr && !hlg);
        mVideoSurface.mDrawnInHlg = hdr && (mPath == RecordingPath.EFFECT || hlg);
        switch (mPath) {
            case EFFECT:
                return effect;
            case RECORDING_RENDERER:
                FrameRenderThread renderer = startRecordingRenderer(hlg);
                if (renderer == null && hlg) {
                    // GL came up unable to draw HLG after all, so the recording goes as it would
                    // have where it can't.
                    mVideoSurface.mDrawnInHlg = false;
                    mPath = recordingPath(false, front, module.isGlAvailable(), timeLapse,
                            cropped, true);
                    renderer = mPath == RecordingPath.RECORDING_RENDERER
                            ? startRecordingRenderer(false) : null;
                }
                if (renderer == null) {
                    mPath = RecordingPath.CAMERA;
                }
                return renderer;
            case CAMERA:
            default:
                return null;
        }
    }

    /**
     * Hands the recorder to the renderer that draws it, if one does, and tells the module whether
     * the file is mirrored.
     *
     * <p>An effect's renderer draws it so that a filter reaches the video as well as the preview
     * and the photograph. A front recording or a time-lapse with no effect gets a renderer of its
     * own. Either way the frame is drawn as the camera would have written it, in the sensor's
     * orientation, because the file is already tagged with the turn that shows it upright; the
     * mirror is then taken across the frame as it is shown, and the middle of it kept where the
     * recording is cut to the view's shape.</p>
     */
    @MainThread
    private void attachRecorderToRenderer(@Nullable FrameRenderThread renderer) {
        Camera2Module module = getModule();
        boolean frontFacing = module.isUsingFrontFacingCamera();
        if (renderer == null) {
            module.setRecordingMirrored(false);
            return;
        }
        Size cameraSize = new Size(mVideoSurface.getWidth(), mVideoSurface.getHeight());
        Size recorded = mVideoSurface.getRecordedSize();
        SurfaceTexture input = renderer.getInputSurfaceTexture();
        if (mPath == RecordingPath.RECORDING_RENDERER && input != null) {
            // The camera writes this renderer frames at the recording's size, not the preview's.
            renderer.setInputBufferSize(cameraSize);
            mRecordingInput = new Surface(input);
        }
        int orientation = mVideoSurface.mOrientationHint;
        // An HDR recording into an HlgRecorder is drawn the camera's HLG as it is.
        boolean hlg = mVideoSurface.mHlgRecorder != null;
        float[] crop = recordingCrop(recorded, cameraSize);
        renderer.addEncoderOutput(mVideoSurface, mVideoSurface.getSurface(), recorded,
                (surfaceTextureMatrix, into) -> System.arraycopy(GlMath.multiply(
                        GlMath.recordingMatrix(surfaceTextureMatrix, orientation, frontFacing),
                        crop), 0, into, 0, into.length),
                orientation, frontFacing, hlg ? HdrEglSurface.HLG : HdrEglSurface.NONE,
                mVideoSurface.mTimeLapse);
        mRecorderDrawn = true;
        module.setRecordingMirrored(frontFacing);
    }

    /**
     * Takes over the recording the camera before handed on: this camera writes into the renderer
     * that draws it, and the renderer turns each frame to the file's tag, which was worked out for
     * the camera the recording started on, and mirrors it as this camera's preview is mirrored.
     *
     * <p>This camera's frames are turned for the display as it was when the recording started,
     * which is what the tag says. A frame is then shown the way this camera's preview showed it
     * then, as the frames before the switch are shown the way that camera's preview showed them.
     * The camera writes at a size it lists at the recording's quality, beside its preview, and the
     * part of the frame drawn is the part this camera's preview shows, as
     * {@link #recordingCrop} keeps on the camera the recording started on: a preview stream of
     * another shape than the recording stream sees another part of the sensor. Where that part's
     * shape still differs from the file's, its middle is kept, so a camera that records smaller
     * or larger frames is scaled to the file's size rather than refused or squashed.</p>
     */
    @MainThread
    private void takeOverRecording(@NonNull StreamConfigurationMap map)
            throws CameraAccessException {
        Camera2Module module = getModule();
        FrameRenderThread effect = module.getEffect();
        FrameRenderThread renderer;
        Size preview = getPreviewSurface().mSize;
        Size input;
        if (mPath == RecordingPath.EFFECT && effect != null) {
            if (effect != mCarried.mRenderer) {
                // A new effect has not drawn this recording yet.
                mRecorderDrawn = false;
            }
            renderer = effect;
            input = preview;
        } else {
            if (mPath == RecordingPath.EFFECT) {
                // The effect that drew it has gone, so the recording gets a renderer of its own.
                mRecorderDrawn = false;
                mPath = RecordingPath.RECORDING_RENDERER;
                startRecordingRenderer(mVideoSurface.mHlgRecorder != null);
            }
            renderer = mRecordingRenderer;
            if (renderer == null || renderer.getInputSurfaceTexture() == null) {
                // The recording cannot go on without GL, so it ends here, with what it has.
                mVideoSurface.stopRecording();
                mPrepareFailed = true;
                throw new CameraAccessException(CameraAccessException.CAMERA_ERROR,
                        "GL stopped, so the recording cannot be carried on to this camera");
            }
            input = mVideoSurface.chooseCarriedCameraSize(map, preview);
            renderer.setInputBufferSize(input);
            mRecordingInput = new Surface(renderer.getInputSurfaceTexture());
        }
        mCarriedInputSize = input;
        int fileRotation = mVideoSurface.mOrientationHint;
        int cameraRotation = module.getRelativeCameraOrientation(mVideoSurface.mDisplayRotation);
        boolean frontFacing = module.isUsingFrontFacingCamera();
        // This camera's preview, not the one the recording started beside, says what it shows.
        Rect shown = mVideoSurface.viewShapedCrop(input, preview);
        float[] crop = GlMath.carriedCrop(mVideoSurface.getRecordedSize(), input, shown,
                fileRotation, cameraRotation);
        FrameRenderThread.TextureTransform transform = (surfaceTextureMatrix, into) ->
                System.arraycopy(GlMath.multiply(GlMath.carriedRecordingMatrix(
                        surfaceTextureMatrix, fileRotation, cameraRotation, frontFacing), crop),
                        0, into, 0, into.length);
        if (mRecorderDrawn) {
            renderer.carryEncoderOutput(mVideoSurface, transform, cameraRotation, frontFacing);
        } else {
            // The camera before wrote straight into the recorder, and has let go of its surface
            // by now: the switch opens this camera only once that one has closed.
            renderer.addEncoderOutput(mVideoSurface, mVideoSurface.getSurface(),
                    mVideoSurface.getRecordedSize(), transform, cameraRotation, frontFacing,
                    mVideoSurface.mHlgRecorder != null ? HdrEglSurface.HLG : HdrEglSurface.NONE,
                    mVideoSurface.mTimeLapse);
            mRecorderDrawn = true;
        }
        // The file holds a stretch from a front camera, mirrored as its preview was, if either
        // camera faced the front.
        module.setRecordingMirrored(frontFacing || module.isFrontVideoMirrored());
    }

    /**
     * What part of its input a renderer draws into the recorder: the part of the camera's frame
     * the recorder is given, on this session's renderer, whose input is that frame. An effect
     * draws from the preview stream instead, whose shape may not be the recording stream's, so
     * it draws the part of the preview stream that shows what the preview shows.
     *
     * @param recorded the size the recorder writes
     * @param cameraSize the size the camera writes the recording's frames at
     */
    @MainThread
    @NonNull
    @VisibleForTesting
    float[] recordingCrop(@NonNull Size recorded, @NonNull Size cameraSize) {
        if (mPath == RecordingPath.EFFECT) {
            Size preview = getPreviewSurface().mSize;
            Rect shown = preview == null ? null : mVideoSurface.viewShapedCrop(preview);
            return shown == null ? GlMath.identity() : GlMath.centerCrop(
                    (float) shown.width() / preview.getWidth(),
                    (float) shown.height() / preview.getHeight());
        }
        return GlMath.centerCrop((float) recorded.getWidth() / cameraSize.getWidth(),
                (float) recorded.getHeight() / cameraSize.getHeight());
    }

    /**
     * Starts the renderer a recording has to itself.
     *
     * @return the renderer, or null when GL will not run here
     */
    @MainThread
    @Nullable
    private FrameRenderThread startRecordingRenderer() {
        return startRecordingRenderer(false);
    }

    /**
     * {@link #startRecordingRenderer()}, one that draws the camera's HLG stream into an HLG
     * encoder when {@code hlg}.
     *
     * @return the renderer, or null when GL will not run here, or will not draw HLG when asked to
     */
    @MainThread
    @Nullable
    private FrameRenderThread startRecordingRenderer(boolean hlg) {
        FrameRenderThread renderer = getModule().startRecordingRenderer(hlg);
        if (renderer == null) {
            return null;
        }
        if (renderer.getInputSurfaceTexture() == null
                || (hlg && (!renderer.isHdrInputReady() || !renderer.canDrawHlgOutput()))) {
            renderer.stop();
            return null;
        }
        mRecordingRenderer = renderer;
        return renderer;
    }

    /** Stops the renderer this recording has to itself, if it has one. */
    @MainThread
    private void stopRecordingRenderer() {
        FrameRenderThread renderer = mRecordingRenderer;
        mRecordingRenderer = null;
        if (renderer != null) {
            renderer.stop();
        }
    }

    public File getFile() {
        return mVideoSurface.mFile;
    }

    boolean isRecording() {
        return mVideoSurface.isRecording();
    }

    /**
     * Whether this session holds the recording, from before its recorder starts until it ends,
     * which it no longer does once handed on to the next camera's session.
     */
    boolean holdsRecording() {
        return !mHandedOn;
    }

    /** Pauses the recorder. One that has not started yet starts paused. */
    @RequiresApi(24)
    @MainThread
    void pauseRecording() {
        mVideoSurface.pauseRecording();
    }

    /** Carries a paused recorder on into the same file. */
    @RequiresApi(24)
    @MainThread
    void resumeRecording() {
        mVideoSurface.resumeRecording();
    }

    /**
     * Whether this recording is a time-lapse a renderer draws, which keeps its own schedule of
     * frames, and so pauses that rather than its recorder.
     */
    boolean drawsTimeLapse() {
        return mVideoSurface.mTimeLapse != null;
    }

    /**
     * Whether this recording is written by an {@link HlgRecorder} rather than MediaRecorder,
     * which is known once the recorder is built.
     */
    boolean recordsThroughHlgRecorder() {
        return mVideoSurface.mHlgRecorder != null;
    }

    static final class VideoSurface extends CameraSurface {
        /**
         * The audio rate to record at, given the profile and the size actually being recorded.
         *
         * <p>The size is chosen apart from the profile, so a recording can be larger than its
         * profile and its audio then too thin. That is raised to the best rate the device
         * publishes, never further and never down.</p>
         *
         * @return the rate to set, or 0 to leave the profile's alone
         */
        @VisibleForTesting
        static int audioBitRateFor(@NonNull CamcorderProfile profile,
                @Nullable CamcorderProfile best, int width, int height) {
            if (best == null || best.audioBitRate <= profile.audioBitRate) {
                return 0;
            }
            long recorded = (long) width * height;
            long inProfile = (long) profile.videoFrameWidth * profile.videoFrameHeight;
            if (recorded <= inProfile) {
                return 0;
            }
            return best.audioBitRate;
        }

        /**
         * The richest profile this camera publishes, for the settings that are not about size.
         *
         * @return the profile, or null for a camera that publishes none
         */
        @Nullable
        private static CamcorderProfile highestProfile(int cameraId) {
            int[] qualities = new int[] {
                    CamcorderProfile.QUALITY_2160P,
                    CamcorderProfile.QUALITY_1080P,
                    CamcorderProfile.QUALITY_720P,
                    CamcorderProfile.QUALITY_480P,
            };
            for (int quality : qualities) {
                try {
                    if (CamcorderProfile.hasProfile(cameraId, quality)) {
                        return CamcorderProfile.get(cameraId, quality);
                    }
                } catch (RuntimeException error) {
                    if (DEBUG) Log.d(TAG, "No profile for quality " + quality, error);
                }
            }
            return null;
        }

        /**
         * The best profile the camera actually has for a requested quality, stepping down until
         * one exists. QUALITY_LOW is guaranteed on every camera, so it is the floor.
         */
        private static CamcorderProfile chooseProfile(int cameraId, CameraView.Quality quality) {
            int[] preferences;
            switch (quality) {
                case MAX:
                    preferences = new int[] {CamcorderProfile.QUALITY_2160P,
                            CamcorderProfile.QUALITY_1080P, CamcorderProfile.QUALITY_720P,
                            CamcorderProfile.QUALITY_480P};
                    break;
                case HIGH:
                    preferences = new int[] {CamcorderProfile.QUALITY_1080P,
                            CamcorderProfile.QUALITY_720P, CamcorderProfile.QUALITY_480P};
                    break;
                case MEDIUM:
                    preferences = new int[] {CamcorderProfile.QUALITY_720P,
                            CamcorderProfile.QUALITY_480P};
                    break;
                case LOW:
                default:
                    preferences = new int[] {CamcorderProfile.QUALITY_480P};
                    break;
            }
            for (int preference : preferences) {
                if (CamcorderProfile.hasProfile(cameraId, preference)) {
                    return CamcorderProfile.get(cameraId, preference);
                }
            }
            return CamcorderProfile.get(cameraId, CamcorderProfile.QUALITY_LOW);
        }

        /**
         * Rescales a profile's bit rate for the frame size actually being recorded.
         *
         * <p>Bit rate requirements track pixel count closely enough for this, and the result is
         * clamped so an odd profile cannot produce an unusable rate.</p>
         */
        static int scaleBitRate(int profileBitRate, int profileWidth, int profileHeight,
                int width, int height) {
            long profilePixels = (long) profileWidth * profileHeight;
            long pixels = (long) width * height;
            if (profileBitRate <= 0 || profilePixels <= 0 || pixels <= 0) {
                return Math.max(MIN_VIDEO_BIT_RATE, profileBitRate);
            }
            long scaled = (long) profileBitRate * pixels / profilePixels;
            return (int) Math.max(MIN_VIDEO_BIT_RATE, Math.min(scaled, MAX_VIDEO_BIT_RATE));
        }

        private int getIntCameraId() {
            try {
                return Integer.parseInt(getCameraId());
            } catch (NumberFormatException e) {
                Log.w(TAG, "Camera ID is not an integer, defaulting to 0 for CamcorderProfile");
                return 0;
            }
        }

        private List<Size> getSizes(StreamConfigurationMap map) {
            Size[] sizes = mCameraView.recordingSizes(map.getOutputSizes(MediaRecorder.class));

            // StreamConfigurationMap.getOutputSizes(MediaRecorder.class) only tells us if the
            // camera supports these sizes. It does not tell us if MediaRecorder supports these
            // sizes, odd as that sounds. Therefore, we need to filter ourselves manually.
            List<Size> filtered;
            if (mCameraView.isBesideOtherCameras()) {
                // Beside another camera, no larger than the concurrent table promises.
                filtered = filter(sizes, Camera2Module.CONCURRENT_OUTPUT_SIZE);
                if (!filtered.isEmpty()) {
                    return filtered;
                }
            }
            int intCameraId = getIntCameraId();
            if (CamcorderProfile.hasProfile(intCameraId, CamcorderProfile.QUALITY_2160P)) {
                filtered = filter(sizes, SIZE_4K);
                if (!filtered.isEmpty()) {
                    return filtered;
                }
            }
            if (CamcorderProfile.hasProfile(intCameraId, CamcorderProfile.QUALITY_1080P)) {
                filtered = filter(sizes, SIZE_1080P);
                if (!filtered.isEmpty()) {
                    return filtered;
                }
            }
            if (CamcorderProfile.hasProfile(intCameraId, CamcorderProfile.QUALITY_720P)) {
                filtered = filter(sizes, SIZE_720P);
                if (!filtered.isEmpty()) {
                    return filtered;
                }
            }
            if (CamcorderProfile.hasProfile(intCameraId, CamcorderProfile.QUALITY_480P)) {
                filtered = filter(sizes, SIZE_480P);
                if (!filtered.isEmpty()) {
                    return filtered;
                }
            }
            return Arrays.asList(sizes);
        }

        /**
         * Whether the recording will be HDR once set up, which its path is chosen by before then.
         * A time-lapse records in SDR: its schedule of kept frames is proven only with the
         * profile's own encoder, not with HEVC Main 10. A constrained high-speed session names no
         * dynamic range, so slow motion is SDR too.
         */
        @MainThread
        boolean willRecordHdr() {
            return mTimeLapseSpeed <= 1 && mHighSpeed == null && mCameraView.recordsHdr();
        }

        private boolean mIsRecordingVideo;
        private boolean mIsInitialized;
        private boolean mAwaitingRecording;
        /** Whether the recording is HDR: HLG, encoded as HEVC Main 10. */
        private boolean mHdr;
        /**
         * The steady frame rate the recording was set up at, which its requests hold the camera
         * to, or 0 for the camera's own.
         */
        private int mFrameRate;
        /**
         * The recorder's input, kept once asked for. The recorder hands out a new Surface object
         * each time, and the session tells its outputs apart by the object it was given.
         */
        @Nullable
        private Surface mRecorderSurface;

        /** Why the recorder could not be prepared, or null if it was, or has not been tried. */
        @Nullable
        private Exception mInitError;

        /** Whether the recording has been stopped, so a second stop does not report it again. */
        private boolean mStopped;
        /**
         * How many times faster than it happened this recording plays, where 1 records normally.
         * Read once, so a change made while recording waits for the next one.
         */
        private final int mTimeLapseSpeed;

        /**
         * Whether the camera writes straight into the recorder, which then keeps a time-lapse's
         * frames itself. Set before {@link #initialize}.
         */
        private boolean mWrittenByCamera;

        /**
         * Whether a renderer draws this HDR recording in HLG, the effect's or one of its own, so
         * that an {@link HlgRecorder} writes it rather than MediaRecorder. Set before
         * {@link #initialize}.
         */
        private boolean mDrawnInHlg;

        /**
         * Which frames the renderer drawing this recording keeps, for a time-lapse a renderer
         * draws. Started once the recorder has, since frames before then would be lost.
         */
        @Nullable
        private TimeLapse mTimeLapse;

        /**
         * The size the recorder writes where a renderer cuts the camera's frames to the view's
         * shape, in the sensor's orientation as the camera's frames are; null where it writes
         * them whole. Set by {@link #initialize}.
         */
        @Nullable
        private Size mCroppedSize;

        /**
         * The maximum duration, in milliseconds of video, where this session ends the recording
         * at it instead of the recorder; 0 where the recorder does, or there is none.
         */
        private long mSessionDurationLimitMillis;

        /** Ends a recording whose maximum duration this session keeps, once it is reached. */
        private final Runnable mSessionDurationLimitReached = () -> {
            Log.w(TAG, "Max duration for recording reached");
            if (mTimeLapse != null) {
                // The renderer kept no frame past the limit, so the stop comes after the last.
                finishLimitedRecording();
            } else if (mIsRecordingVideo && mCameraView.isRecording()) {
                // The recorder still runs, so this is an ordinary stop, at the video's last frame.
                mCameraView.stopRecording();
            }
        };

        /**
         * How long is left, in milliseconds of recording, until {@link
         * #mSessionDurationLimitReached} ends the recording, as of {@link #mLimitCountedFrom}.
         * The time paused does not count.
         */
        private long mLimitRemainingMillis;

        /**
         * When the recording last started or resumed, in milliseconds on the uptime clock, from
         * which the time left until the limit is counted down.
         */
        private long mLimitCountedFrom;

        /**
         * How far the file is tagged to be turned clockwise when it is shown, which is the turn a
         * renderer drawing into the recorder mirrors across.
         */
        private int mOrientationHint;

        /**
         * The display's rotation when {@link #mOrientationHint} was worked out, which a camera
         * the recording is carried on to has its frames turned for, to match the tag.
         */
        private int mDisplayRotation;

        /**
         * The quality the recording was set up at, which a camera it is carried on to writes its
         * frames at too; null until {@link #initialize} sizes it.
         */
        @Nullable
        private CameraView.Quality mRecordingQuality;

        private MediaRecorder mMediaRecorder;
        /**
         * Writes an HDR recording drawn through an effect, in {@link #mMediaRecorder}'s place, or
         * null for every other recording.
         */
        @Nullable
        private HlgRecorder mHlgRecorder;
        /**
         * Writes a slow-motion recording that keeps one of the camera's frames in so many, in
         * {@link #mMediaRecorder}'s place, which cannot drop frames; null for every other
         * recording.
         */
        @Nullable
        private SlowMotionRecorder mSlowMotionRecorder;

        @NonNull
        private final File mFile;
        private final CameraSurface mPreviewSurface;

        /** What a slow-motion recording is made at, or null for an ordinary recording. */
        @Nullable
        private final HighSpeed mHighSpeed;

        VideoSurface(Camera2Module cameraView, @NonNull File file, CameraSurface previewSurface,
                @Nullable HighSpeed highSpeed) {
            super(cameraView);
            mFile = file;
            mPreviewSurface = previewSurface;
            // The module refuses a recording that asks for both, so slow motion is never sped up.
            mTimeLapseSpeed = highSpeed == null ? cameraView.getTimeLapseSpeed() : 1;
            mHighSpeed = highSpeed;
        }

        /**
         * The size the camera would write an ordinary recording's frames at for a quality, beside
         * this preview, without a recording: nothing is opened, and the surface made to ask is
         * never initialized.
         */
        @NonNull
        static Size cameraSizeFor(@NonNull Camera2Module module, @NonNull CameraSurface preview,
                @NonNull StreamConfigurationMap map, @NonNull CameraView.Quality quality) {
            return new VideoSurface(module, new File(""), preview, null)
                    .chooseCameraSize(map, quality);
        }

        /** The size the camera writes this recording's frames at. */
        @NonNull
        Size chooseCameraSize(@NonNull StreamConfigurationMap map) {
            return chooseCameraSize(map, getQuality());
        }

        /** The size the camera writes this recording's frames at, for a quality. */
        @NonNull
        private Size chooseCameraSize(@NonNull StreamConfigurationMap map,
                @NonNull CameraView.Quality quality) {
            return chooseCameraSize(map, mPreviewSurface.mSize, quality);
        }

        /**
         * The size a camera this recording is carried on to writes its frames at, beside that
         * camera's preview: at the quality the recording was set up at, which the view's quality
         * may have moved on from since, as a session after the recording takes.
         */
        @NonNull
        Size chooseCarriedCameraSize(@NonNull StreamConfigurationMap map, @NonNull Size preview) {
            return chooseCameraSize(map, preview,
                    mRecordingQuality != null ? mRecordingQuality : getQuality());
        }

        /**
         * The size the active camera writes a recording's frames at for a quality, beside a
         * preview of this size, whose shape it takes where outputs take the view's.
         */
        @NonNull
        private Size chooseCameraSize(@NonNull StreamConfigurationMap map, @NonNull Size preview,
                @NonNull CameraView.Quality quality) {
            if (mHighSpeed != null) {
                return mHighSpeed.mSize;
            }
            // A phone whose outputs are cropped at other sizes records at the one CameraX tested.
            Size verified = mCameraView.verifiedSize(Camera2Quirks.Output.PRIVATE);
            return verified != null ? verified : chooseSize(getSizes(map), preview, quality);
        }

        /**
         * The centred part of a camera stream that shows what the preview shows, which has the
         * view's shape once the file is turned upright, as CameraX's view port keeps; null where
         * the whole stream is kept. That is where outputs do not take the view's shape (matching
         * the preview's aspect ratio is off, or a ratio was asked for, which wins over the
         * view's), where the stream shows just what the preview does already, and in slow
         * motion, which the camera writes itself.
         *
         * @param frame the size of the stream the recording is drawn from: its own, or the
         *     preview's where an effect draws it
         */
        @Nullable
        Rect viewShapedCrop(@NonNull Size frame) {
            return viewShapedCrop(frame, mPreviewSurface.mSize);
        }

        /**
         * {@link #viewShapedCrop(Size)} beside a preview stream of this size: the active camera's,
         * which for a recording carried on to it is not the one the recording started beside.
         */
        @Nullable
        Rect viewShapedCrop(@NonNull Size frame, @Nullable Size preview) {
            if (mHighSpeed != null || !mCameraView.matchesViewShape()) {
                return null;
            }
            CameraCharacteristics characteristics = mCameraView.getCameraCharacteristics();
            Rect activeArray = characteristics == null ? null
                    : characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            return ShownPart.of(frame, preview, activeArray,
                    mCameraView.getRelativeCameraOrientation(), mCameraView.getWidth(),
                    mCameraView.getHeight());
        }

        /**
         * Cuts what the recorder writes to what the preview shows, in the view's shape, where a
         * renderer draws it: the camera writes only the sizes it lists, a renderer any. Each side
         * is rounded down to a size the encoder takes.
         *
         * @param mimeType the type of video the recorder encodes
         */
        private void cropToViewShape(@NonNull String mimeType) {
            mCroppedSize = null;
            Rect crop = mWrittenByCamera ? null : viewShapedCrop(mSize);
            if (crop == null) {
                return;
            }
            Size alignment = encoderAlignment(mimeType);
            int width = crop.width() / alignment.getWidth() * alignment.getWidth();
            int height = crop.height() / alignment.getHeight() * alignment.getHeight();
            if (width > 0 && height > 0) {
                mCroppedSize = new Size(width, height);
            }
        }

        /**
         * What each side of a frame a video encoder takes is a multiple of: 2 where nothing
         * says otherwise, which every encoder takes for its chroma.
         */
        @NonNull
        @VisibleForTesting
        static Size encoderAlignment(@NonNull String mimeType) {
            try {
                for (MediaCodecInfo info
                        : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                    if (!info.isEncoder() || !Arrays.asList(info.getSupportedTypes())
                            .contains(mimeType)) {
                        continue;
                    }
                    MediaCodecInfo.VideoCapabilities video =
                            info.getCapabilitiesForType(mimeType).getVideoCapabilities();
                    if (video != null) {
                        return new Size(Math.max(video.getWidthAlignment(), 2),
                                Math.max(video.getHeightAlignment(), 2));
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to read what sizes the video encoder takes", e);
            }
            return new Size(2, 2);
        }

        /** The type of video a recorder's encoder writes, or AVC's for one this cannot name. */
        @NonNull
        @VisibleForTesting
        static String videoMimeType(int videoEncoder) {
            switch (videoEncoder) {
                case MediaRecorder.VideoEncoder.H263:
                    return MediaFormat.MIMETYPE_VIDEO_H263;
                case MediaRecorder.VideoEncoder.MPEG_4_SP:
                    return MediaFormat.MIMETYPE_VIDEO_MPEG4;
                case MediaRecorder.VideoEncoder.VP8:
                    return MediaFormat.MIMETYPE_VIDEO_VP8;
                case MediaRecorder.VideoEncoder.HEVC:
                    return MediaFormat.MIMETYPE_VIDEO_HEVC;
                case MediaRecorder.VideoEncoder.H264:
                default:
                    return MediaFormat.MIMETYPE_VIDEO_AVC;
            }
        }

        /** The size the recorder writes: the camera's frame, or the part of it the view shows. */
        @NonNull
        Size getRecordedSize() {
            return mCroppedSize != null ? mCroppedSize : mSize;
        }

        @Override
        @RequiresPermission(Manifest.permission.RECORD_AUDIO)
        void initialize(StreamConfigurationMap map) {
            if (DEBUG) Log.d(TAG, "Initializing VideoSession");
            mRecordingQuality = getQuality();
            super.initialize(chooseCameraSize(map, mRecordingQuality));
            mCroppedSize = null;

            mHdr = willRecordHdr();
            if (mHdr && Build.VERSION.SDK_INT >= 34 && mDrawnInHlg) {
                // Drawn through GL, which MediaRecorder would write as BT.601: see HlgRecorder.
                initializeHlgRecorder();
                return;
            }
            if (mHighSpeed != null && mHighSpeed.dropsFrames() && Build.VERSION.SDK_INT >= 29) {
                initializeSlowMotionRecorder(mHighSpeed);
                return;
            }
            try {
                mRecorderSurface = null;
                boolean timeLapse = mTimeLapseSpeed > 1;
                // A time-lapse keeps its profile's frame rate, which its capture rate is worked
                // out from; the codec asked for applies to it as to any other recording.
                mFrameRate = mHighSpeed == null && !timeLapse ? steadyFrameRate() : 0;
                CameraView.VideoCodec codec = videoCodec();
                long maxDuration = mCameraView.getMaxVideoDuration();
                mSessionDurationLimitMillis = sessionDurationLimitMillis(
                        maxDuration, Build.VERSION.SDK_INT);
                mMediaRecorder = new MediaRecorder();
                // Sound the app asked for more of than MediaRecorder gives is recorded apart from
                // the picture, which MediaRecorder then records alone. A time-lapse or slow
                // motion records none.
                boolean sound = !timeLapse && mHighSpeed == null
                        && !mCameraView.recordsOwnSound() && mCameraView.recordsSound();
                if (sound) {
                    // CAMCORDER rather than MIC: on a phone with several microphones it selects
                    // the one facing the same way as the camera, and it applies the camcorder
                    // tuning instead of the voice-call tuning. The voice tuning is automatic gain
                    // control and noise suppression built for speech, which audibly pumps on
                    // music and on room ambience - exactly the material a camera records.
                    mMediaRecorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
                    if (Build.VERSION.SDK_INT >= 28) {
                        chooseInput(mMediaRecorder, mCameraView.getAudioInput());
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        MicrophoneDirections.choose(mMediaRecorder,
                                mCameraView.getMicrophoneDirection());
                    }
                }
                mMediaRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                int intCameraId = getIntCameraId();
                CamcorderProfile profile = chooseProfile(intCameraId, getQuality());
                if (mHighSpeed != null) {
                    setUpSlowMotion(profile, mHighSpeed, codec);
                } else if (timeLapse) {
                    TimeLapse.setUpRecorder(mMediaRecorder, profile,
                            mWrittenByCamera ? mTimeLapseSpeed : 1,
                            codec == CameraView.VideoCodec.AUTO ? profile.videoCodec
                                    : VideoFormats.mediaRecorderEncoder(codec));
                    mTimeLapse = mWrittenByCamera
                            ? null : new TimeLapse(mTimeLapseSpeed, profile.videoFrameRate,
                                    mSessionDurationLimitMillis);
                } else if (mHdr) {
                    setHdrProfile(mMediaRecorder, profile, Camera2Module.main10Level(),
                            mFrameRate, sound);
                } else if (codec != CameraView.VideoCodec.AUTO || mFrameRate > 0) {
                    VideoFormats.setProfile(mMediaRecorder, profile,
                            codec == CameraView.VideoCodec.AUTO ? profile.videoCodec
                                    : VideoFormats.mediaRecorderEncoder(codec), mFrameRate, sound);
                } else if (sound) {
                    mMediaRecorder.setProfile(profile);
                } else {
                    setVideoProfile(mMediaRecorder, profile);
                }
                cropToViewShape(videoMimeType(mHdr ? MediaRecorder.VideoEncoder.HEVC
                        : codec == CameraView.VideoCodec.AUTO ? profile.videoCodec
                                : VideoFormats.mediaRecorderEncoder(codec)));
                Size recorded = getRecordedSize();
                mMediaRecorder.setOutputFile(mFile.getAbsolutePath());
                if (mSessionDurationLimitMillis == 0) {
                    mMediaRecorder.setMaxDuration((int) maxDuration);
                }
                mMediaRecorder.setMaxFileSize(mCameraView.getMaxVideoSize());
                mMediaRecorder.setOnInfoListener((mr, what, extra) -> {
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
                mMediaRecorder.setVideoSize(recorded.getWidth(), recorded.getHeight());
                // setProfile fixed the bit rate to the profile's own resolution, but the size
                // above is chosen separately, from what the camera supports at this quality and
                // at the preview's aspect ratio, so the two routinely disagree. Left alone, a
                // smaller frame is written at a wastefully high rate and a larger one is starved.
                mMediaRecorder.setVideoEncodingBitRate(videoBitRate(profile,
                        mHdr ? CameraView.VideoCodec.HEVC : codec));
                // setProfile set the audio rate from the profile too, and it falls short in the
                // same way.
                int audioBitRate = !sound ? 0 : audioBitRateFor(
                        profile, highestProfile(intCameraId), recorded.getWidth(),
                        recorded.getHeight());
                if (audioBitRate > 0) {
                    mMediaRecorder.setAudioEncodingBitRate(audioBitRate);
                }
                mDisplayRotation = mCameraView.getDisplayRotation();
                mOrientationHint = mCameraView.getRelativeCameraOrientation();
                mMediaRecorder.setOrientationHint(mOrientationHint);

                Location location = getLocation();
                if (location != null) {
                    mMediaRecorder.setLocation((float) location.getLatitude(), (float) location.getLongitude());
                }

                mMediaRecorder.prepare();
                mIsInitialized = true;
            } catch (IOException | RuntimeException e) {
                // A RuntimeException as well: setAudioSource throws one without the microphone.
                Log.e(TAG, "Failed to initialize", e);
                mInitError = e;
            }
        }

        /**
         * The maximum duration, in milliseconds of video, at which this session ends a recording
         * itself rather than telling the recorder, or 0 to tell the recorder.
         *
         * <p>Any recording on Android 8 to 11. There, a surface recording that reaches its limit
         * can crash mediaserver: the recorder stops its encoder, and the stop() that has to follow
         * to finish the file hands that encoder a stop time, dereferencing it if it has already
         * drained and been released. The file is left without its movie header. A time-lapse's
         * frames come too far apart to keep the encoder busy, so it has drained by then every
         * time, and on the Android 9 emulator an ordinary recording's has too. Before Android 8,
         * stop() hands the encoder no stop time, and from Android 12 it checks the encoder is
         * still there.</p>
         *
         * @param maxDurationMillis the recording's maximum duration, 0 or less for none
         */
        @VisibleForTesting
        static long sessionDurationLimitMillis(long maxDurationMillis, int sdkInt) {
            if (sdkInt < 26 || sdkInt >= 31) {
                return 0;
            }
            return Math.max(maxDurationMillis, 0);
        }

        /**
         * How long a recording runs, in milliseconds, to reach a duration of video: a
         * time-lapse's video plays faster than it was taken, and slow motion's slower.
         *
         * @param slowMotionFrameRate the frames a second slow motion is taken at, or 0
         */
        @VisibleForTesting
        static long recordingMillisFor(long videoMillis, int timeLapseSpeed,
                int slowMotionFrameRate) {
            if (timeLapseSpeed > 1) {
                return videoMillis * timeLapseSpeed;
            }
            if (slowMotionFrameRate > SlowMotion.PLAYBACK_FRAME_RATE) {
                return videoMillis * SlowMotion.PLAYBACK_FRAME_RATE / slowMotionFrameRate;
            }
            return videoMillis;
        }

        /**
         * Sets the recorder up for slow motion from a profile's container and codec, in place of
         * {@link MediaRecorder#setProfile}, which would set up audio too.
         *
         * <p>The camera fills the surface at the capture rate and the file plays at the playback
         * rate, so a player shows the frames further apart than they were taken. MediaRecorder
         * records video alone in this mode, so there is no audio source to set either. The file
         * plays at the rate an ordinary one does, so it gets an ordinary file's bit rate, set by
         * the caller for its size.</p>
         */
        private void setUpSlowMotion(@NonNull CamcorderProfile profile,
                @NonNull HighSpeed highSpeed, @NonNull CameraView.VideoCodec codec) {
            mMediaRecorder.setOutputFormat(profile.fileFormat);
            mMediaRecorder.setVideoEncoder(codec == CameraView.VideoCodec.AUTO
                    ? profile.videoCodec : VideoFormats.mediaRecorderEncoder(codec));
            mMediaRecorder.setVideoFrameRate(SlowMotion.PLAYBACK_FRAME_RATE);
            mMediaRecorder.setCaptureRate(highSpeed.getFrameRate());
        }

        /**
         * Sets up a {@link SlowMotionRecorder} in MediaRecorder's place, for slow motion that keeps
         * one of the camera's frames in so many, with everything MediaRecorder would have been
         * given: the codec, the bit rate for the size, the orientation, the location and the
         * limits. It records no sound, as slow motion through MediaRecorder records none.
         */
        @RequiresApi(29)
        private void initializeSlowMotionRecorder(@NonNull HighSpeed highSpeed) {
            CamcorderProfile profile = chooseProfile(getIntCameraId(), getQuality());
            CameraView.VideoCodec codec = videoCodec();
            String mimeType = videoMimeType(codec == CameraView.VideoCodec.AUTO
                    ? profile.videoCodec : VideoFormats.mediaRecorderEncoder(codec));
            mFrameRate = 0;
            cropToViewShape(mimeType);
            mDisplayRotation = mCameraView.getDisplayRotation();
            mOrientationHint = mCameraView.getRelativeCameraOrientation();
            SlowMotionRecorder.Settings settings = new SlowMotionRecorder.Settings(mimeType,
                    getRecordedSize(), highSpeed.getFrameRate(), videoBitRate(profile, codec),
                    mOrientationHint, getLocation(), mCameraView.getMaxVideoDuration(),
                    mCameraView.getMaxVideoSize());
            SlowMotionRecorder recorder = new SlowMotionRecorder(mFile, settings,
                    new SlowMotionRecorder.Listener() {
                        @Override
                        public void onLimitReached() {
                            Log.w(TAG, "A limit for the recording was reached");
                            finishLimitedRecording();
                        }

                        @Override
                        public void onError() {
                            // Stopped now rather than at the caller's stop, which then reports it.
                            finishLimitedRecording();
                        }
                    });
            try {
                recorder.prepare();
                mSlowMotionRecorder = recorder;
                mRecorderSurface = recorder.getSurface();
                mIsInitialized = true;
            } catch (IOException e) {
                Log.e(TAG, "Failed to initialize a slow-motion recording", e);
                mInitError = e;
            }
        }

        /**
         * Sets up an {@link HlgRecorder} in MediaRecorder's place, with everything MediaRecorder
         * would have been given: the profile's frame rate, the bit rates rescaled to the size, the
         * profile's audio, the orientation, the location and the limits.
         */
        @RequiresApi(34)
        @RequiresPermission(Manifest.permission.RECORD_AUDIO)
        private void initializeHlgRecorder() {
            int intCameraId = getIntCameraId();
            CamcorderProfile profile = chooseProfile(intCameraId, getQuality());
            cropToViewShape(MediaFormat.MIMETYPE_VIDEO_HEVC);
            Size recorded = getRecordedSize();
            int audioBitRate = audioBitRateFor(profile, highestProfile(intCameraId),
                    recorded.getWidth(), recorded.getHeight());
            mDisplayRotation = mCameraView.getDisplayRotation();
            mOrientationHint = mCameraView.getRelativeCameraOrientation();
            mFrameRate = steadyFrameRate();
            HlgRecorder.Settings settings = new HlgRecorder.Settings(
                    recorded,
                    mFrameRate > 0 ? mFrameRate : profile.videoFrameRate,
                    videoBitRate(profile, CameraView.VideoCodec.HEVC),
                    Camera2Module.main10Level(), profile.audioSampleRate, profile.audioChannels,
                    audioBitRate > 0 ? audioBitRate : profile.audioBitRate, mOrientationHint,
                    getLocation(), mCameraView.getMaxVideoDuration(),
                    mCameraView.getMaxVideoSize());
            settings.log = mCameraView.recordsLog();
            // As MediaRecorder is set up: no sound where the app asked for none, or where it is
            // recorded apart.
            settings.sound = !mCameraView.recordsOwnSound() && mCameraView.recordsSound();
            HlgRecorder recorder = new HlgRecorder(mFile, settings, new HlgRecorder.Listener() {
                @Override
                public void onLimitReached() {
                    Log.w(TAG, "A limit for the recording was reached");
                    finishLimitedRecording();
                }

                @Override
                public void onError() {
                    // Stopped now rather than at the caller's stop, which then reports it.
                    finishLimitedRecording();
                }
            });
            if (settings.sound && getContext().checkSelfPermission(
                    Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                // MediaRecorder fails to start without it, and so does this.
                Log.e(TAG, "Recording needs the RECORD_AUDIO permission");
                return;
            }
            try {
                recorder.setSound(mCameraView.newSoundProcessor(), mCameraView.getAudioInput(),
                        mCameraView.getMicrophoneDirection());
                recorder.prepare();
                mHlgRecorder = recorder;
                mRecorderSurface = recorder.getSurface();
                mIsInitialized = true;
            } catch (IOException e) {
                Log.e(TAG, "Failed to initialize an HLG recording", e);
            }
        }

        /**
         * Sets up a recorder the way {@link MediaRecorder#setProfile} would for the picture
         * alone, for a recording whose sound is recorded apart from it: setProfile sets the sound
         * up too, which MediaRecorder refuses without a sound source.
         */
        @VisibleForTesting
        static void setVideoProfile(@NonNull MediaRecorder recorder,
                @NonNull CamcorderProfile profile) {
            recorder.setOutputFormat(profile.fileFormat);
            recorder.setVideoFrameRate(profile.videoFrameRate);
            recorder.setVideoSize(profile.videoFrameWidth, profile.videoFrameHeight);
            recorder.setVideoEncodingBitRate(profile.videoBitRate);
            recorder.setVideoEncoder(profile.videoCodec);
        }

        /** Records from the sound input the app chose, if it chose one. */
        @RequiresApi(28)
        private static void chooseInput(@NonNull MediaRecorder recorder,
                @Nullable AudioDeviceInfo input) {
            if (input != null && !recorder.setPreferredDevice(input)) {
                Log.w(TAG, "The audio input " + input.getProductName() + " was refused");
            }
        }

        /**
         * Sets up a recorder the way {@link MediaRecorder#setProfile} would, except that the
         * video is HEVC Main 10. The camera's 10-bit HLG frames then reach the file as HLG; a
         * profile's own encoder is 8-bit, and setProfile allows no other encoder after it.
         */
        @VisibleForTesting
        static void setHdrProfile(@NonNull MediaRecorder recorder,
                @NonNull CamcorderProfile profile, int level, int frameRate) {
            setHdrProfile(recorder, profile, level, frameRate, true);
        }

        /**
         * {@link #setHdrProfile(MediaRecorder, CamcorderProfile, int, int)}, with the profile's
         * sound when {@code sound}, or the picture alone.
         */
        static void setHdrProfile(@NonNull MediaRecorder recorder,
                @NonNull CamcorderProfile profile, int level, int frameRate, boolean sound) {
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setVideoFrameRate(frameRate > 0 ? frameRate : profile.videoFrameRate);
            recorder.setVideoSize(profile.videoFrameWidth, profile.videoFrameHeight);
            recorder.setVideoEncodingBitRate(profile.videoBitRate);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC);
            if (Build.VERSION.SDK_INT >= 26) {
                recorder.setVideoEncodingProfileLevel(
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, level);
            }
            if (!sound) {
                return;
            }
            recorder.setAudioEncodingBitRate(profile.audioBitRate);
            recorder.setAudioChannels(profile.audioChannels);
            recorder.setAudioSamplingRate(profile.audioSampleRate);
            recorder.setAudioEncoder(profile.audioCodec);
        }

        /**
         * The steady frame rate asked for, where the camera holds that rate, or 0 for the
         * camera's own.
         */
        private int steadyFrameRate() {
            int asked = mCameraView.getVideoFrameRate();
            if (asked > 0 && !mCameraView.getSupportedVideoFrameRates().contains(asked)) {
                Log.w(TAG, "This camera doesn't hold " + asked + " frames a second; recording"
                        + " at its own");
                return 0;
            }
            return asked;
        }

        /** The codec asked for, where this device has an encoder for it, or AUTO. */
        @NonNull
        private CameraView.VideoCodec videoCodec() {
            CameraView.VideoCodec asked = mCameraView.getVideoCodec();
            if (!mCameraView.getSupportedVideoCodecs().contains(asked)) {
                Log.w(TAG, "No encoder for " + asked + "; recording with the camera's own");
                return CameraView.VideoCodec.AUTO;
            }
            return asked;
        }

        /**
         * The bit rate to record at: the one asked for, held to the encoder's range, or else the
         * profile's, scaled to the size chosen and the frame rate held.
         */
        private int videoBitRate(@NonNull CamcorderProfile profile,
                @NonNull CameraView.VideoCodec codec) {
            int asked = VideoFormats.clampBitRate(codec, mCameraView.getVideoBitRate());
            if (asked > 0) {
                return asked;
            }
            Size recorded = getRecordedSize();
            int scaled = scaleBitRate(profile.videoBitRate, profile.videoFrameWidth,
                    profile.videoFrameHeight, recorded.getWidth(), recorded.getHeight());
            return mFrameRate > 0 && profile.videoFrameRate > 0
                    ? (int) Math.min(Integer.MAX_VALUE,
                            (long) scaled * mFrameRate / profile.videoFrameRate)
                    : scaled;
        }

        /** The steady frame rate the recording was set up at, or 0 for the camera's own. */
        int getFrameRate() {
            return mFrameRate;
        }

        @Override
        Surface getSurface() {
            if (mRecorderSurface == null && mMediaRecorder != null) {
                mRecorderSurface = mMediaRecorder.getSurface();
            }
            return mRecorderSurface;
        }

        boolean isRecording() {
            return mIsRecordingVideo;
        }

        void startRecording() {
            if (mMediaRecorder == null && mHlgRecorder == null && mSlowMotionRecorder == null) {
                Log.w(TAG, "Cannot record. Failed to initialize.");
                return;
            }

            try {
                mCameraView.onRecordingStarting();
                startRecorder();
                mIsRecordingVideo = true;
                if (mTimeLapse != null) {
                    mTimeLapse.start();
                }
                if (mSessionDurationLimitMillis > 0) {
                    // How long it takes to record that much video. A renderer's time-lapse keeps
                    // no frame past the limit, so a late stop adds none.
                    mLimitRemainingMillis = recordingMillisFor(mSessionDurationLimitMillis,
                            mTimeLapseSpeed, mHighSpeed == null ? 0 : mHighSpeed.getFrameRate());
                    mLimitCountedFrom = SystemClock.uptimeMillis();
                    mCameraView.getHandler().postDelayed(mSessionDurationLimitReached,
                            mLimitRemainingMillis);
                }
                // Paused before the first frame reached the recorder, or before this recorder
                // was built again for the same file.
                if (mCameraView.isRecordingPaused()) {
                    pauseRecorder();
                }
            } catch (IllegalStateException e) {
                Log.e(TAG, "Unable to start recording", e);
                onVideoFailed(mCameraView.recordingError("Could not start the recorder", mFile, e));
            } catch (RuntimeException e) {
                // MediaRecorder can crash with 'start failed.'
                Log.e(TAG, "Let me guess. 'start failed.'?", e);
                onVideoFailed(mCameraView.recordingError("Could not start the recorder", mFile, e));
            }
        }

        /** Pauses the recorder once started; {@link #startRecording} pauses one that is not. */
        void pauseRecording() {
            if (mIsRecordingVideo) {
                pauseRecorder();
            }
        }

        /** Carries a paused recorder on into the same file. */
        void resumeRecording() {
            if (mIsRecordingVideo) {
                resumeRecorder();
            }
        }

        /**
         * Pauses whatever writes the file. A time-lapse a renderer draws pauses its schedule
         * rather than the recorder: MediaRecorder takes the time paused off the frames after it,
         * on the scale they were taken at, which would put them behind the frames before it on
         * the time-lapse's compressed one. Its maximum duration's countdown stops too.
         */
        private void pauseRecorder() {
            // Read just before the recorder is told, and passed on once it has paused, so the
            // camera's motion is left out from the moment its frames are.
            long pausedNs = SystemClock.elapsedRealtimeNanos();
            try {
                if (mHlgRecorder != null && Build.VERSION.SDK_INT >= 34) {
                    mHlgRecorder.pause();
                } else if (mSlowMotionRecorder != null && Build.VERSION.SDK_INT >= 29) {
                    mSlowMotionRecorder.pause();
                } else if (mTimeLapse != null) {
                    mTimeLapse.pause();
                } else if (Build.VERSION.SDK_INT >= 24) {
                    mMediaRecorder.pause();
                } else {
                    return;
                }
            } catch (IllegalStateException e) {
                Log.e(TAG, "Unable to pause the recording", e);
                return;
            }
            mCameraView.onRecorderPaused(pausedNs);
            if (mSessionDurationLimitMillis > 0) {
                mCameraView.getHandler().removeCallbacks(mSessionDurationLimitReached);
                mLimitRemainingMillis -= SystemClock.uptimeMillis() - mLimitCountedFrom;
            }
        }

        /**
         * Carries on whatever writes the file, and its maximum duration's countdown. MediaRecorder
         * keeps a little of each pause in its file; an HlgRecorder, and a time-lapse whose
         * schedule paused while the recorder ran on, keep none of it.
         */
        private void resumeRecorder() {
            long resumedNs = SystemClock.elapsedRealtimeNanos();
            long keptNs;
            try {
                if (mHlgRecorder != null && Build.VERSION.SDK_INT >= 34) {
                    mHlgRecorder.resume();
                    keptNs = 0;
                } else if (mSlowMotionRecorder != null && Build.VERSION.SDK_INT >= 29) {
                    mSlowMotionRecorder.resume();
                    keptNs = 0;
                } else if (mTimeLapse != null) {
                    mTimeLapse.resume();
                    keptNs = 0;
                } else if (Build.VERSION.SDK_INT >= 24) {
                    mMediaRecorder.resume();
                    keptNs = ICameraModule.MEDIA_RECORDER_PAUSE_KEPT_NS;
                } else {
                    return;
                }
            } catch (IllegalStateException e) {
                Log.e(TAG, "Unable to resume the recording", e);
                return;
            }
            mCameraView.onRecorderResumed(resumedNs, keptNs);
            if (mSessionDurationLimitMillis > 0) {
                mLimitCountedFrom = SystemClock.uptimeMillis();
                mCameraView.getHandler().postDelayed(mSessionDurationLimitReached,
                        Math.max(0, mLimitRemainingMillis));
            }
        }

        /**
         * Starts the recorder that writes the file. Every recorder this session writes through
         * starts here, just after the module hears of it, since the camera's motion is timed from
         * the first frame the recorder keeps.
         */
        private void startRecorder() {
            // Either recorder takes the frames captured from when start() is called.
            mCameraView.onRecorderStarted();
            if (mHlgRecorder != null && Build.VERSION.SDK_INT >= 34) {
                mHlgRecorder.start();
            } else if (mSlowMotionRecorder != null && Build.VERSION.SDK_INT >= 29) {
                mSlowMotionRecorder.start();
            } else {
                mMediaRecorder.start();
            }
        }

        /**
         * Stops the recorder that writes the file. Every recorder this session writes through
         * stops here, just after the module hears of it, since the camera's motion is timed back
         * from the last frame the recorder keeps.
         */
        private void stopRecorder() {
            // Either recorder keeps the frames captured until stop() is called.
            mCameraView.onRecorderStopping();
            if (mHlgRecorder != null && Build.VERSION.SDK_INT >= 34) {
                mHlgRecorder.stop();
            } else if (mSlowMotionRecorder != null && Build.VERSION.SDK_INT >= 29) {
                mSlowMotionRecorder.stop();
            } else {
                mMediaRecorder.stop();
            }
        }

        /**
         * Delivers a recording that MediaRecorder ended on its own because the duration or file
         * size limit was reached. MediaRecorder has stopped capturing by this point but the file
         * is only finalized by stop(), so hand the session back to the module as an explicit
         * stopRecording() would and let it tear the VideoSession down.
         */
        private void finishLimitedRecording() {
            mCameraView.onRecorderStoppedItself();
            mCameraView.getHandler().post(() -> {
                if (mIsRecordingVideo && mCameraView.isRecording()) {
                    mCameraView.stopRecording();
                }
            });
        }

        void stopRecording() {
            mCameraView.getHandler().removeCallbacks(mSessionDurationLimitReached);
            if (mStopped) {
                return;
            }
            mStopped = true;
            if (mAwaitingRecording) {
                mAwaitingRecording = false;
                if (DEBUG) Log.d(TAG, "Cancelled recording before it started");
                onVideoFailed(new CameraError.Cancelled(
                        "The recording was stopped before it started"));
                return;
            }
            if (mIsRecordingVideo) {
                mIsRecordingVideo = false;
                boolean stopped = false;
                try {
                    // A time-lapse is not told to finish first, as CameraX's is. MediaRecorder
                    // takes the moment it stops at inside stop(), so a frame stamped now could
                    // land just before it and be kept, a gap of the whole recording's length.
                    // Its frames all stamped behind that moment, it waits a short timeout
                    // instead, and keeps the frames that arrive meanwhile on the schedule.
                    stopRecorder();
                    stopped = true;
                    mCameraView.onRecordingStopped();
                    if (mMediaRecorder != null) {
                        mMediaRecorder.reset();
                    }
                    showVideoConfirmation(mFile);
                } catch (RuntimeException e) {
                    // MediaRecorder can crash with 'stop failed.'
                    Log.e(TAG, "Let me guess. 'stop failed.'?", e);
                    if (!stopped) {
                        // The recording has ended all the same, so its tone still plays.
                        mCameraView.onRecordingStopped();
                    }
                    onVideoFailed(CameraErrors.writeFailed(
                            "Could not finish the recording", mFile, e));
                }
            } else {
                onVideoFailed(new CameraError.Unknown("The recording never started"));
            }
        }

        @Override
        void close() {
            mCameraView.getHandler().removeCallbacks(mSessionDurationLimitReached);
            mRecorderSurface = null;
            if (mMediaRecorder != null) {
                mMediaRecorder.release();
                mMediaRecorder = null;
            }
            if (mHlgRecorder != null && Build.VERSION.SDK_INT >= 34) {
                mHlgRecorder.release();
            }
            mHlgRecorder = null;
            if (mSlowMotionRecorder != null && Build.VERSION.SDK_INT >= 29) {
                mSlowMotionRecorder.release();
            }
            mSlowMotionRecorder = null;
        }
    }
}
