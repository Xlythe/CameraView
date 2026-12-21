package com.xlythe.view.camera.v2;

import android.Manifest;
import android.content.pm.PackageManager;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ColorSpace;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.ColorSpaceProfiles;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ImageReader;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.Pair;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;

import com.xlythe.view.camera.Burst;
import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.OpenCameras;
import com.xlythe.view.camera.CameraLens;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.DngWriter;
import com.xlythe.view.camera.ExifCaptureParameters;
import com.xlythe.view.camera.FrameCalibration;
import com.xlythe.view.camera.Face;
import com.xlythe.view.camera.FaceTracker;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.HdrStreams;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.LensGeometry;
import com.xlythe.view.camera.LensOptics;
import com.xlythe.view.camera.ManualExposure;
import com.xlythe.view.camera.MeteringAreas;
import com.xlythe.view.camera.SegmentationAnalyzer;
import com.xlythe.view.camera.SlowMotion;
import com.xlythe.view.camera.TransformMath;
import com.xlythe.view.camera.VideoFormats;
import com.xlythe.view.camera.WhiteBalanceRequest;
import com.xlythe.view.camera.ZoomMath;
import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.HdrFrameRenderer;
import com.xlythe.view.camera.stream.MotionPhotoRecorder;
import com.xlythe.view.camera.stream.VideoRecorder;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;

import androidx.annotation.AnyThread;
import androidx.annotation.ChecksSdkIntAtLeast;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresPermission;
import androidx.core.content.ContextCompat;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;

import static java.lang.String.format;

/**
 * A wrapper around the Camera2 APIs. Camera2 has some peculiarities, such as crashing if you attach
 * too many surfaces (or too large a surface) to a capture session. To get around that, we define
 * {@link Session}s that list out compatible surfaces and creates capture requests for them.
 */
@RequiresApi(21)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public class Camera2Module extends ICameraModule {
    /**
     * DynamicRangeProfiles.STANDARD: an 8-bit stream, which every camera has. Named here because
     * the class it belongs to arrived in API 33.
     */
    static final long STANDARD_PROFILE = 1L;

    /**
     * CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_DEFAULT: a stream the camera tunes as it
     * sees fit. Named here because stream use cases arrived in API 33.
     */
    static final long DEFAULT_STREAM_USE_CASE = 0L;

    /**
     * CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD: a stream a recording is
     * encoded from, which the camera tunes as it does the encoder's own.
     */
    static final long VIDEO_RECORD_STREAM_USE_CASE = 3L;

    /** The level {@link #main10Level()} found, once it has looked. */
    @Nullable
    private static Integer sMain10Level;

    /** Maximum automatic reopen attempts before reporting a terminal Camera2 failure. */
    private static final int MAX_REOPEN_ATTEMPTS = 1;

    private static final String EXTRA_DEVICE_ID = "device_id";

    // It seems like, when Lollipop was released, 1080p was settled on as the 'default' resolution.
    // Camera2 has a long table of different combinations of preview, picture, and video with the
    // repeated requirement "Up to either 1080p, or the largest size supported by the device.
    // Whichever is smaller." To go past 1080p requires limiting another column on the table. As a
    // general rule, we don't go past 1080p unless we test on a wide range of devices.
    static final Size MAX_SUPPORTED_SIZE = new Size(1920, 1080);

    /**
     * The largest preview a camera streaming beside another is promised: s720p in the guaranteed
     * concurrent stream combinations, which give every such camera a preview this size or smaller
     * and one more output.
     */
    static final Size CONCURRENT_PREVIEW_SIZE = new Size(1280, 720);

    /**
     * The largest still or recording a camera streaming beside another is promised: s1440p in
     * the same table.
     */
    static final Size CONCURRENT_OUTPUT_SIZE = new Size(1920, 1440);

    /**
     * The largest preview the camera is guaranteed to manage alongside a full-size still capture.
     *
     * <p>Camera2's guaranteed stream combinations define PREVIEW as the largest output at most
     * 1920x1080 and at most the display size, and every level of that table is written in terms
     * of it, so exceeding either half leaves guaranteed territory. We only ever applied the 1080p
     * half, which over-asks on a device whose panel is smaller.</p>
     *
     * <p>When the device can be asked directly, through isSessionConfigurationSupported from API
     * 29, a larger preview is used if it says yes. Anything else, including an older API, a
     * refusal or a failure to answer, keeps the guaranteed size: the worst case is exactly the
     * behavior that shipped.</p>
     */
    @NonNull
    Size getPreviewSizeCap(@NonNull List<Size> candidates) {
        if (mBesideOthers) {
            // Beside another camera only the concurrent table applies, and it asks for less.
            return largestWithin(candidates, CONCURRENT_PREVIEW_SIZE) != null
                    ? CONCURRENT_PREVIEW_SIZE : smallestOrCap(candidates, CONCURRENT_PREVIEW_SIZE);
        }
        Size guaranteed = guaranteedPreviewCap(displaySize());
        if (largestWithin(candidates, guaranteed) == null) {
            // Every output this camera offers is larger than the panel, which happens on a small
            // screen paired with a normal sensor. Admit the smallest one rather than nothing.
            Size smallest = smallestOf(candidates);
            return smallest == null ? guaranteed : smallest;
        }

        Size largest = largestWithin(candidates, null);
        if (largest == null || !exceeds(largest, guaranteed)) {
            return guaranteed;
        }
        if (isPreviewSizeSupported(largest)) {
            if (DEBUG) Log.d(TAG, "Camera confirmed a preview larger than the guaranteed size");
            return largest;
        }
        return guaranteed;
    }

    /** The smallest candidate, or the cap itself when there are none. */
    @NonNull
    private static Size smallestOrCap(@NonNull List<Size> candidates, @NonNull Size cap) {
        Size smallest = smallestOf(candidates);
        return smallest == null ? cap : smallest;
    }

    /** The smallest candidate by area, or null when there are none. */
    @Nullable
    static Size smallestOf(@NonNull List<Size> candidates) {
        Size best = null;
        for (Size size : candidates) {
            if (best == null
                    || (long) size.getWidth() * size.getHeight()
                    < (long) best.getWidth() * best.getHeight()) {
                best = size;
            }
        }
        return best;
    }

    /** Intersects the two halves of the table's PREVIEW definition. */
    @NonNull
    static Size guaranteedPreviewCap(@Nullable Size displaySize) {
        if (displaySize == null) {
            return MAX_SUPPORTED_SIZE;
        }
        // The display is reported in its current orientation, and camera sizes are always
        // landscape, so compare against its long and short edges rather than width and height.
        int longEdge = Math.max(displaySize.getWidth(), displaySize.getHeight());
        int shortEdge = Math.min(displaySize.getWidth(), displaySize.getHeight());
        return new Size(
                Math.min(MAX_SUPPORTED_SIZE.getWidth(), longEdge),
                Math.min(MAX_SUPPORTED_SIZE.getHeight(), shortEdge));
    }

    /** True when either dimension of a size is past the cap. */
    static boolean exceeds(@NonNull Size size, @NonNull Size cap) {
        return size.getWidth() > cap.getWidth() || size.getHeight() > cap.getHeight();
    }

    /** The largest candidate within an optional cap, by area. */
    @Nullable
    static Size largestWithin(@NonNull List<Size> candidates, @Nullable Size cap) {
        Size best = null;
        for (Size size : candidates) {
            if (cap != null && exceeds(size, cap)) {
                continue;
            }
            if (best == null
                    || (long) size.getWidth() * size.getHeight()
                    > (long) best.getWidth() * best.getHeight()) {
                best = size;
            }
        }
        return best;
    }

    @Nullable
    private Size displaySize() {
        try {
            DisplayMetrics metrics = getContext().getResources().getDisplayMetrics();
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
                return null;
            }
            return new Size(metrics.widthPixels, metrics.heightPixels);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to read the display size", error);
            return null;
        }
    }

    /**
     * Asks the camera whether it would configure a preview of this size next to a full-size
     * still capture. Returns false whenever the answer is anything but a clear yes.
     */
    private boolean isPreviewSizeSupported(@NonNull Size previewSize) {
        CameraDevice device = mCameraDevice;
        if (device == null || Build.VERSION.SDK_INT < 29) {
            return false;
        }

        ImageReader probeReader = null;
        try {
            Size stillSize = largestStillSize(
                    characteristicsOf(getActiveCamera()));
            if (stillSize == null) {
                return false;
            }

            // A throwaway reader stands in for the still-capture stream, so the combination can
            // be checked without building, and then tearing down, the real session.
            probeReader = ImageReader.newInstance(stillSize.getWidth(), stillSize.getHeight(),
                    ImageFormat.JPEG, 1);
            List<OutputConfiguration> outputs = Arrays.asList(
                    new OutputConfiguration(previewSize, SurfaceTexture.class),
                    new OutputConfiguration(probeReader.getSurface()));
            SessionConfiguration configuration = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, mHandler::post,
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(@NonNull CameraCaptureSession session) {}
                        @Override public void onConfigureFailed(@NonNull CameraCaptureSession session) {}
                    });
            return device.isSessionConfigurationSupported(configuration);
        } catch (CameraAccessException | RuntimeException error) {
            // Anything but a clear yes keeps the guaranteed size, including a device that cannot
            // answer the question at all.
            if (DEBUG) Log.d(TAG, "Camera could not confirm the preview size", error);
            return false;
        } finally {
            if (probeReader != null) {
                probeReader.close();
            }
        }
    }

    /**
     * The largest still a session may put beside the preview: the unbinned one where a MAX
     * picture would use it, so that the probe asks about the pair the session configures.
     */
    @VisibleForTesting
    @Nullable
    Size largestStillSize(@NonNull CameraCharacteristics characteristics) {
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size stillSize = map == null ? null
                : largestWithin(Arrays.asList(map.getOutputSizes(ImageFormat.JPEG)), null);
        if (Build.VERSION.SDK_INT >= 31 && getQuality() == CameraView.Quality.MAX) {
            StreamConfigurationMap unbinned = maximumResolutionMap(characteristics);
            Size[] sizes = unbinned == null ? null : unbinned.getOutputSizes(ImageFormat.JPEG);
            Size largest = sizes == null ? null : largestWithin(Arrays.asList(sizes), null);
            if (largest != null && (stillSize == null || exceeds(largest, stillSize))) {
                stillSize = largest;
            }
        }
        return stillSize;
    }

    /**
     * The stream configurations of this camera's sensor read out unbinned, or null when it has
     * none a still can use. See {@link #maximumResolutionMap}.
     */
    @Nullable
    StreamConfigurationMap getMaximumResolutionMap() {
        // A lens picked streams binned, as its camera's unbinned sizes are the logical camera's.
        if (Build.VERSION.SDK_INT < 31 || activeLens() != null) {
            return null;
        }
        try {
            return maximumResolutionMap(
                    characteristicsOf(getActiveCamera()));
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its unbinned sizes", error);
            return null;
        }
    }

    /**
     * A sensor that combines neighbouring pixels by default can read every pixel out instead,
     * through a second stream configuration map.
     *
     * <p>The map can be present on a camera without the ultra high resolution capability, as a
     * placeholder whose stream combinations nothing guarantees, so the capability decides.</p>
     */
    @RequiresApi(31)
    @VisibleForTesting
    @Nullable
    static StreamConfigurationMap maximumResolutionMap(
            @NonNull CameraCharacteristics characteristics) {
        int[] capabilities =
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (capabilities == null) {
            return null;
        }
        for (int capability : capabilities) {
            if (capability
                    == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR) {
                return characteristics.get(
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
            }
        }
        return null;
    }

    /**
     * Moves a region of the active array onto the unbinned sensor's, which is what a request in
     * maximum resolution mode reads its regions against. Null when either array is unknown,
     * since a region left in the binned coordinates lands on the wrong part of the scene.
     */
    @RequiresApi(31)
    @Nullable
    Rect toMaximumResolution(@Nullable Rect region) {
        if (region == null) {
            return null;
        }
        try {
            CameraCharacteristics characteristics =
                    characteristicsOf(getActiveCamera());
            return scaleRegion(region,
                    characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                    characteristics.get(
                            CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION));
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its unbinned array", error);
            return null;
        }
    }

    /** Scales a region from one array onto another, or null when either is unknown or empty. */
    @VisibleForTesting
    @Nullable
    static Rect scaleRegion(@NonNull Rect region, @Nullable Rect from, @Nullable Rect to) {
        if (from == null || to == null || from.width() <= 0 || from.height() <= 0) {
            return null;
        }
        float scaleX = (float) to.width() / from.width();
        float scaleY = (float) to.height() / from.height();
        return new Rect(
                to.left + Math.round((region.left - from.left) * scaleX),
                to.top + Math.round((region.top - from.top) * scaleY),
                to.left + Math.round((region.right - from.left) * scaleX),
                to.top + Math.round((region.bottom - from.top) * scaleY));
    }

    /**
     * This is how we'll talk to the camera.
     */
    @NonNull
    private final CameraManager mCameraManager;

    /**
     * The GL pipeline the camera frames go through, or null when nothing is drawing them.
     *
     * <p>Only up while a renderer or a texture provider is set, because it costs a thread, an
     * EGL context and a texture, and because routing frames through it changes what the camera
     * is asked to write to - a camera that nothing is drawing should go straight to the
     * preview as it always has.</p>
     */
    @Nullable
    private FrameRenderThread mEffect;

    /** Set once GL has failed here, so the camera carries on without offering effects again. */
    private boolean mGlUnavailable;

    /**
     * The open camera's calibration and zoom, for a renderer to project with. Kept up to date
     * whether or not anything is drawing, so an effect that starts later finds it ready.
     */
    private final LensOptics.Geometry mLensGeometry = new LensOptics.Geometry();

    /**
     * Whether the recording being made, or the last one made, is mirrored in the file.
     *
     * <p>Decided by each recording rather than once for the camera, because a front recording
     * is only mirrored when it went through GL. It outlives the recording on purpose: the
     * confirmation that plays the file back asks after the recording has stopped.</p>
     */
    private boolean mRecordingMirrored;

    /**
     * Whether frames can be put through GL on the way out.
     *
     * <p>True, which it was not: the frames of a Camera2 session go to the surfaces in that
     * session, and those surfaces can be the renderer's as easily as the preview's. What makes
     * it work for the photograph as well as the preview is that a still is taken through a
     * second input at the camera's own resolution rather than off the preview stream - an
     * effect that drew the preview into the photograph would quietly turn a twelve megapixel
     * camera into a two megapixel one.</p>
     */
    @Override
    public boolean isFrameEffectSupported() {
        return !mGlUnavailable;
    }

    @Override
    public void setFrameRenderer(@Nullable FrameRenderer renderer) {
        super.setFrameRenderer(renderer);
        runOnMainThread(this::applyFrameEffect);
    }

    @Override
    public void setCameraTextureProvider(@Nullable CameraTextureProvider provider) {
        super.setCameraTextureProvider(provider);
        runOnMainThread(this::applyFrameEffect);
    }

    /**
     * Runs the action now on the main thread, as CameraX does, so a picture asked for on the
     * caller's next line already finds the camera waiting for the session the change needs. From
     * any other thread it is posted there.
     */
    private void runOnMainThread(@NonNull Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mHandler.post(action);
        }
    }

    @MainThread
    @Override
    protected void onFrameDrawingChanged() {
        mHandler.post(this::applyFrameEffect);
    }

    /**
     * Brings the pipeline into line with what is to be drawn: the caller's renderer, or the
     * library's background blur, or nothing while the camera's own photo mode is on.
     *
     * <p>Rebuilds the session only when the pipeline comes up or goes down, because that is
     * when the surfaces the camera writes to change. Changing what is drawn is a field on a
     * renderer that is already running, and reconfiguring the camera for it would drop frames
     * for nothing.</p>
     */
    @MainThread
    private void applyFrameEffect() {
        if (updateFrameEffect()) {
            restartActiveSession();
        }
    }

    /**
     * {@link #applyFrameEffect} without the rebuild, for a caller that rebuilds the session
     * anyway.
     *
     * <p>A closed camera brings nothing up: it has no frames to draw, and a renderer started for
     * a camera that is never opened would run for as long as the process does. {@link #open}
     * brings up whatever is wanted by then, and {@link #close} takes it down.</p>
     *
     * @return whether the pipeline came up or went down, which the session has to be rebuilt for
     */
    @MainThread
    private boolean updateFrameEffect() {
        return mIsOpen && reconcileFrameEffect();
    }

    /**
     * Brings the renderer into line with what is to be drawn, whether or not the camera is open.
     *
     * @return whether the pipeline came up or went down, which the session has to be rebuilt for
     */
    @MainThread
    private boolean reconcileFrameEffect() {
        if (!isFrameEffectSupported()) {
            // A subclass that draws the frames itself, which the AR backend does.
            return false;
        }
        FrameRenderer renderer = effectRenderer();
        boolean wanted = wantsEffect();
        boolean hdrAllowed = wanted && allowsHdrEffect();
        boolean log = hdrAllowed && getDynamicRange() == CameraView.DynamicRange.LOG;
        FrameRenderThread running = mEffect;
        if (running != null && wanted && running.isHdrInputAllowed() == hdrAllowed) {
            running.setFrameRenderer(renderer);
            running.setLogEncoding(log);
            return false;
        }
        if (running == null && !wanted) {
            return false;
        }
        if (running != null) {
            // Gone either way: no longer wanted, or wanted with a context of the other kind,
            // since only the library's own renderers are drawn in the one that takes HDR.
            mEffect = null;
            stopOnceUndrawn(running);
        }
        if (wanted) {
            FrameRenderThread effect = new FrameRenderThread("CameraViewCamera2Renderer");
            configureEffect(effect);
            effect.setHdrInputAllowed(hdrAllowed);
            effect.setLogEncoding(log);
            if (effect.start()) {
                mEffect = effect;
            } else {
                // A device whose driver will not give us a context is a device the camera still
                // has to work on, so the effect is refused and not offered again.
                mGlUnavailable = true;
                if (running == null) {
                    return false;
                }
            }
        }
        // The still is built around whether frames are drawn: through the renderer's own input,
        // or straight into the camera's JPEG reader. A picture asked for before the camera has
        // configured the new session waits for it, as it does after a format change, rather than
        // going to the outgoing session, which has the other output.
        mAwaitingStillSession = true;
        return true;
    }

    /**
     * Stops an effect no longer wanted once no camera session draws into its input: after the
     * session swap that drops it has stopped the session before on the closing thread, or at once
     * where no session is running.
     */
    @MainThread
    private void stopOnceUndrawn(@NonNull FrameRenderThread effect) {
        if (mCaptureSession == null && mRetirement == null) {
            effect.stop();
        } else {
            mLeavingEffects.add(effect);
        }
    }

    /** Stops the effects that waited for the camera session drawing into them to stop. */
    @MainThread
    private void stopLeavingEffects() {
        if (mLeavingEffects.isEmpty()) {
            return;
        }
        List<FrameRenderThread> effects = new ArrayList<>(mLeavingEffects);
        mLeavingEffects.clear();
        for (FrameRenderThread effect : effects) {
            effect.stop();
        }
    }

    /**
     * Whether the frames have to go through GL, which they do while anything draws them. Asked
     * from any thread, since what a closed camera offers depends on it.
     */
    @AnyThread
    boolean wantsEffect() {
        return effectRenderer() != null || getDrawingTextureProvider() != null;
    }

    /** Readies a pipeline that has not started yet, which is when its texture is decided. */
    @MainThread
    void configureEffect(@NonNull FrameRenderThread effect) {
        effect.setCameraTextureProvider(getDrawingTextureProvider());
        effect.setFrameRenderer(effectRenderer());
        effect.setGeometrySource(mLensGeometry);
    }

    /**
     * The session a camera runs while it is not recording: the preview and pictures, beside the
     * attached stream if one is.
     */
    @MainThread
    @NonNull
    Session createIdleSession() {
        return newPictureSession();
    }

    /**
     * What the camera device reports to, given the callback this module would use. A camera
     * shared with another client wraps it in that client's.
     */
    @NonNull
    CameraDevice.StateCallback wrapDeviceCallback(@NonNull CameraDevice.StateCallback callback) {
        return callback;
    }

    /** The open camera, or null while none is. */
    @Nullable
    CameraDevice getCameraDevice() {
        return mCameraDevice;
    }

    /** The session the camera is running, or null while none is configured. */
    @Nullable
    Session getActiveSession() {
        return mActiveSession;
    }

    /** The pipeline, for the sessions that have to point the camera at it. */
    @Nullable
    FrameRenderThread getEffect() {
        return mEffect;
    }

    /**
     * What draws the frames: the caller's renderer, or, for a log recording without one, the
     * camera's own frames drawn as they are, which brings up the pipeline that encodes them in
     * log. Null when nothing needs to draw.
     */
    @Nullable
    private FrameRenderer effectRenderer() {
        // What draws now: nothing while the camera's own photo mode is on.
        FrameRenderer renderer = getDrawingRenderer();
        if (renderer == null && !isPhotoModeOn()
                && getDynamicRange() == CameraView.DynamicRange.LOG
                && Build.VERSION.SDK_INT >= 34) {
            return CAMERA_FRAMES;
        }
        return renderer;
    }

    /** Draws the camera's frames as they are, in HLG or SDR, for a log recording. */
    private static final HdrFrameRenderer CAMERA_FRAMES = frame -> false;

    /**
     * Whether an effect may be handed the camera's HLG stream: HDR is wanted, on Android 14 or
     * later, for an output that is HDR, and the frames are drawn by one of the library's own
     * renderers, which draw HLG as well as SDR. A caller's renderer, or a camera texture of a
     * caller's, is drawn from SDR frames as it always has been.
     */
    private boolean allowsHdrEffect() {
        return wantsHlg() && effectCouldDrawHdr() && drawsHdrOutput();
    }

    /** Whether the dynamic range asked for is recorded from the camera's HLG: HDR, or log. */
    private boolean wantsHlg() {
        CameraView.DynamicRange range = getDynamicRange();
        return range == CameraView.DynamicRange.HDR || range == CameraView.DynamicRange.LOG;
    }

    /**
     * Whether an effect can draw into an output that is HDR, which is the only reason for the
     * camera to stream HLG into it: the preview, where the display shows HDR, or a recording in
     * HEVC Main 10, on Android 14 and up where EGL makes HLG windows. The camera streams HLG
     * into the effect only while one is in use ({@link #effectInputProfile}); otherwise it
     * streams SDR and nothing is tone-mapped, exactly as before an effect could draw HLG, since
     * the tone map is measured on one camera.
     */
    @MainThread
    @VisibleForTesting
    boolean drawsHdrOutput() {
        return Build.VERSION.SDK_INT >= 34 && HdrEglSurface.isSupported(HdrEglSurface.HLG)
                && (showsHdrPreview() || main10Level() > 0);
    }

    /**
     * Whether the renderer set could draw HDR, as far as can be known before its effect is made:
     * one of the library's own, on Android 14 and up, where EGL makes HLG windows.
     */
    private boolean effectCouldDrawHdr() {
        return Build.VERSION.SDK_INT >= 34 && effectRenderer() instanceof HdrFrameRenderer
                && getDrawingTextureProvider() == null
                && HdrEglSurface.isSupported(HdrEglSurface.HLG);
    }

    /**
     * Whether this camera streams HLG10 beside an 8-bit output in one request, which an effect
     * needs: its still input stays 8-bit.
     */
    @RequiresApi(33)
    private boolean streamsHlgBesideSdr(@Nullable CameraCharacteristics characteristics) {
        if (characteristics == null
                || hdrProfile(characteristics) != DynamicRangeProfiles.HLG10) {
            return false;
        }
        DynamicRangeProfiles profiles = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
        return profiles != null && streamsBeside(
                profiles.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10));
    }

    /**
     * The profile the camera streams into the effect's input: HLG10 where the effect came up able
     * to draw it, this camera streams it, and an HDR output is in use - the preview on a display
     * that shows HDR, or this session's recording - and otherwise 8-bit, as before.
     *
     * <p>The still input and anything else beside it stay 8-bit, so a camera has to take an HLG10
     * output and an 8-bit one in the same request; one that says it cannot streams 8-bit.</p>
     *
     * @param recordsHdr whether the session records in HEVC Main 10
     */
    @MainThread
    @RequiresApi(33)
    long effectInputProfile(boolean recordsHdr) {
        FrameRenderThread effect = mEffect;
        // A log recording's preview streams HLG too, to be shown through the LUT.
        if (effect == null || !effect.isHdrInputReady() || !effect.canDrawHlgOutput()
                || !allowsHdrEffect() || !(recordsHdr || showsHdrPreview()
                        || getDynamicRange() == CameraView.DynamicRange.LOG)) {
            return STANDARD_PROFILE;
        }
        return streamsHlgBesideSdr(getCameraCharacteristics())
                ? DynamicRangeProfiles.HLG10 : STANDARD_PROFILE;
    }

    /**
     * Whether a profile whose capture request constraints are these can share a request with an
     * 8-bit output. An empty set is no constraint at all.
     */
    @VisibleForTesting
    static boolean streamsBeside(@NonNull Set<Long> constraints) {
        return constraints.isEmpty() || constraints.contains(STANDARD_PROFILE);
    }

    /** Whether GL is still worth trying here, which it is until it has failed once. */
    @MainThread
    boolean isGlAvailable() {
        return !mGlUnavailable;
    }

    /**
     * Brings up a renderer for a recording to have to itself, while no effect is running.
     *
     * <p>A failure here counts against GL as a failed effect does, so neither a later recording
     * nor an effect tries it again.</p>
     *
     * @return the renderer, running, or null when GL will not run here
     */
    @MainThread
    @Nullable
    FrameRenderThread startRecordingRenderer() {
        return startRecordingRenderer(false);
    }

    /**
     * {@link #startRecordingRenderer()}, able to draw the camera's HLG stream when {@code hlg},
     * for an HDR recording: whether it came up able to is for the caller to ask it.
     */
    @MainThread
    @Nullable
    FrameRenderThread startRecordingRenderer(boolean hlg) {
        if (mGlUnavailable) {
            return null;
        }
        FrameRenderThread renderer = new FrameRenderThread("CameraViewCamera2Recorder");
        renderer.setHdrInputAllowed(hlg);
        if (!renderer.start()) {
            mGlUnavailable = true;
            return null;
        }
        return renderer;
    }

    /**
     * Whether an HDR recording that no effect draws is drawn by a renderer of its own instead, in
     * HLG into an {@link HlgRecorder}, as one through an effect is, so that a lens switch can
     * hand it on: on Android 14 and up, where GL draws an HLG stream and EGL makes HLG windows,
     * on a camera that streams HLG10 beside its 8-bit still, and where a switch could carry it.
     * Otherwise the camera writes it straight into MediaRecorder, and a switch waits for it, as
     * before. Asked again once the renderer is up, which may not draw HLG after all.
     */
    @MainThread
    boolean drawsOwnHdrRecording() {
        return Build.VERSION.SDK_INT >= 34 && !mGlUnavailable && !mBesideOthers
                && HdrEglSurface.isSupported(HdrEglSurface.HLG)
                && streamsHlgBesideSdr(getCameraCharacteristics()) && hasAnotherCamera();
    }

    /** Called by a recording once it knows whether its file is mirrored. */
    @MainThread
    void setRecordingMirrored(boolean mirrored) {
        mRecordingMirrored = mirrored;
    }

    /**
     * True for a front recording that went through GL, which mirrors it as its preview is
     * mirrored, and false for one that could not, which plays unmirrored.
     */
    @Override
    public boolean isFrontVideoMirrored() {
        return mRecordingMirrored;
    }

    /**
     * Whether frames are drawn. A closed camera runs no renderer, so for one this says whether it
     * will draw once it opens, which is what anything asked of it before then is about.
     */
    @Override
    protected boolean isDrawingFrames() {
        return mEffect != null || (!mIsOpen && isFrameEffectSupported() && wantsEffect());
    }

    /** The frames being segmented, or null when nothing is. */
    @Nullable
    private FrameStream mSegmentationStream;

    /** The model the segmented frames go to, or null when nothing is segmenting. */
    @Nullable
    private SegmentationAnalyzer mSegmentationAnalyzer;

    /** Who hears the masks, kept to start segmenting again on another lens, or null. */
    @Nullable
    private CameraView.SegmentationListener mSegmentationListener;

    /**
     * Starts segmenting frames, through a stream of this session's own.
     *
     * <p>Camera2 has no analysis use case to borrow, so the frames come from a
     * {@link FrameStream} - the same one an app would use for its own detection - which adds a
     * reader to the session alongside whatever else is in it. That is a second stream, not a
     * third: while an effect is running the camera writes one stream into the renderer, so the
     * reader brings the total to two.</p>
     *
     * <p>It takes the frames the way a caller's own analyzer would, so the two cannot both run.
     * Said here rather than discovered later: an app that wants to segment and scan barcodes at
     * once needs its own model for one of them.</p>
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    @Override
    protected boolean startBlurSegmentation(@NonNull CameraView.SegmentationListener listener) {
        return startSegmentation(listener);
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override
    protected boolean startSegmentation(CameraView.SegmentationListener listener) {
        if (listener == null) {
            throw new NullPointerException("listener cannot be null");
        }
        if (!isFrameAnalysisSupported()) {
            // The one case that is this camera's: the segmenter has no frames to read.
            Log.w(TAG, "This camera cannot hand its frames to the segmenter");
            return false;
        }
        stopSegmentation();
        SegmentationAnalyzer analyzer;
        try {
            analyzer = new SegmentationAnalyzer(listener, mHandler::post);
        } catch (RuntimeException | LinkageError error) {
            // The model ships inside the app, so what fails here is ML Kit, which builds the
            // client from components it registers as the app starts: it was never initialised,
            // or a minifier dropped the components. That is the app's setup, not the device, and
            // the log says so. Reported rather than thrown: a camera library may not take an app
            // down because a vision dependency is missing.
            Log.w(TAG, SegmentationAnalyzer.UNAVAILABLE, error);
            return false;
        }
        try {
            FrameStream stream = FrameStream.forLibrary(getLibraryCanvas(),
                    new FrameStream.Params().setMaxSize(SegmentationAnalyzer.maxFrameSize()),
                    analyzer);
            stream.start();
            mSegmentationStream = stream;
            mSegmentationAnalyzer = analyzer;
            mSegmentationListener = listener;
            return true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to start segmenting frames", error);
            analyzer.close();
            return false;
        }
    }

    /**
     * Segments the next lens's frames through a stream of their own, if anything is segmenting.
     *
     * <p>A stream keeps the size and the labels of the lens it started on - its reader is sized
     * for that lens's preview, and its frames say whether that lens was mirrored - so carrying it
     * over would hand the camera a surface it may not take and the model frames marked the wrong
     * way round.</p>
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    private void restartSegmentation() {
        CameraView.SegmentationListener listener = mSegmentationListener;
        if (listener != null) {
            startSegmentation(listener);
        }
    }

    @Override
    protected void stopSegmentation() {
        FrameStream stream = mSegmentationStream;
        SegmentationAnalyzer analyzer = mSegmentationAnalyzer;
        mSegmentationStream = null;
        mSegmentationAnalyzer = null;
        mSegmentationListener = null;
        // Neither waits: the analyzer releases its model off this thread, once the frame it may
        // be reading is done, and reads no frame after it closes.
        if (stream != null) {
            stream.closeWithoutWaiting();
        }
        if (analyzer != null) {
            analyzer.close();
        }
    }

    /** The frames faces are found in, or null when nothing is finding them. */
    @Nullable
    private FrameStream mFaceStream;

    /**
     * Where the face frames go, kept to start again on another lens and when the camera reopens,
     * until {@link #stopFaceTracking}; or null.
     */
    @Nullable
    private FaceTracker mFaceTracker;

    /**
     * Starts handing frames to a face tracker, through a stream of this session's own, as
     * segmenting does and for the same reasons. Frames are capped at the size the tracker reads.
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    @Override
    protected boolean startFaceTracking(@NonNull FaceTracker tracker) {
        if (!isFrameAnalysisSupported()) {
            return false;
        }
        closeFaceStream();
        try {
            FrameStream stream = FrameStream.forLibrary(getCanvas(), new FrameStream.Params()
                    .setMaxSize(new Size(FaceTracker.MAX_FRAME_SIDE, FaceTracker.MAX_FRAME_SIDE)),
                    tracker);
            stream.start();
            mFaceStream = stream;
            mFaceTracker = tracker;
            return true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to start finding faces", error);
            mFaceTracker = null;
            return false;
        }
    }

    /**
     * Finds faces in the next lens's frames through a stream of their own, if anything is finding
     * them, for the reasons {@link #restartSegmentation} gives; and in the frames of a camera
     * opening again after a close, which stopped the last stream.
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    private void restartFaceTracking() {
        FaceTracker tracker = mFaceTracker;
        if (tracker != null) {
            startFaceTracking(tracker);
        }
    }

    @Override
    protected void stopFaceTracking() {
        mFaceTracker = null;
        FrameStream stream = mFaceStream;
        mFaceStream = null;
        if (stream != null) {
            // Not waited for: the tracker is closed next, and its own release waits for the
            // frame it may be reading.
            stream.closeWithoutWaiting();
        }
    }

    /**
     * Stops the face frames, keeping the tracker to start again when the camera reopens. Waits
     * briefly for the frame being read, since the same tracker reads the next stream's frames,
     * which have to follow this stream's in time.
     */
    private void closeFaceStream() {
        FrameStream stream = mFaceStream;
        mFaceStream = null;
        if (stream != null) {
            stream.close();
        }
    }

    /**
     * This is the id of the camera (eg. front or back facing) that we're currently using.
     */
    @Nullable
    private String mActiveCamera;

    /**
     * The stream attached by a caller - frames for analysis, or an encoder for a live stream - or
     * null when none is. Every session built while it is attached carries it, so a recording, a
     * settings change or the camera reopening does not quietly drop it. Main thread only.
     */
    @Nullable
    private VideoRecorder.SurfaceProvider mStreamProvider;

    /**
     * The frame streams sharing one stream's frames, once two have been attached at once, or
     * null. They share until the last of them is let go, even after another stream has taken the
     * sessions' place. Main thread only.
     */
    @Nullable
    private SharedFrames mSharedFrames;

    /** The cameras that would not configure a still beside a stream, which are not asked again. */
    private final Set<String> mStillBesideStreamRefused = new HashSet<>();

    /** Which photo modes each camera runs through the phone maker's processing. */
    @NonNull
    private final ExtensionSupport mExtensionSupport;

    /**
     * The cameras that would not configure a stream beside a recording, which are not asked
     * again: their recordings leave the stream out, and it picks up again once they end.
     */
    private final Set<String> mStreamBesideRecordingRefused = new HashSet<>();

    /**
     * The cameras that would not configure a session whose streams are named for what they are
     * for, which are not asked again: their streams are left for the camera to tune.
     */
    private final Set<String> mStreamUseCasesRefused = new HashSet<>();

    /**
     * Whether a stream attached during a recording is to be carried into it once the recording
     * runs in a session it can be handed on from: one attached as the recorder was still
     * starting, or as a lens switch was carrying the recording to the other camera. Main thread.
     */
    private boolean mStreamAwaitsRecording;

    /**
     * The current capture session. There is one capture session per {@link Session}.
     */
    @Nullable
    private CameraCaptureSession mCaptureSession;

    /**
     * The currently active camera. This may be a front facing camera or a back facing one.
     */
    @Nullable
    private CameraDevice mCameraDevice;

    /**
     * A handler to receive callbacks from the camera on.
     */
    @NonNull
    private final Handler mHandler;

    /**
     * A session that's attempting, but has not yet become, the active session.
     */
    @Nullable
    private Session mRegisteringSession;

    /**
     * The session {@link #setSession} builds once the one before it has closed, or null. Any
     * session asked for meanwhile takes its place.
     */
    @Nullable
    private Session mNextSession;

    /**
     * The session the camera is moving on from while its camera session stops on the closing
     * thread, or null. {@link #mNextSession} is built once it is done. Main thread only.
     */
    @Nullable
    private Retirement mRetirement;

    /**
     * Effects no longer wanted that a camera session may still be drawing into, each stopped once
     * that session has stopped, as the session's own surfaces are released. Main thread only.
     */
    @NonNull
    private final List<FrameRenderThread> mLeavingEffects = new ArrayList<>();

    /**
     * The currently active session. See {@link PictureSession} and {@link VideoSession}.
     */
    @Nullable
    private Session mActiveSession;

    /** The face detection mode the repeating request carries, or null when faces are not wanted. */
    @Nullable
    private Integer mFaceDetectMode;

    /** How many faces the last report had, so an empty camera is not reported every frame. */
    private int mLastFaceCount;

    /** Whether a focus request is still waiting on the camera to report what came of it. */
    private boolean mIsFocusPending;

    /** The ISO the camera's own metering last chose, or 0 before it has. Main thread. */
    private int mMeteredIso;

    /** The exposure time it last chose, in nanoseconds, or 0 before it has. Main thread. */
    private long mMeteredTimeNanos;

    /**
     * Whether auto-exposure has settled in the running capture session, so that a hold keeps a
     * settled exposure rather than a camera's first guess. Main thread.
     */
    private boolean mAutoExposureSettled;

    /** Whether auto white balance has settled in the running capture session. Main thread. */
    private boolean mAutoWhiteBalanceSettled;

    /** Whether the running capture session has been asked to hold its focus. Main thread. */
    private boolean mFocusTriggered;

    /**
     * The metering area of the point last focused on, in {@link CameraView#focus}'s coordinates,
     * where a spot meters, or null for none since the camera opened. Main thread.
     */
    @Nullable
    private Rect mFocusedArea;

    /** Ends the wait for a session's auto-exposure and white balance to say they settled. */
    private final Runnable mSettleTimeout = () -> onSettled(true, true);

    /**
     * The camera whose auto-exposure and white balance have been waited on, or null. A new
     * session on that camera, for a recording say, keeps what it settled on.
     */
    @Nullable
    private CameraDevice mSettledDevice;

    /**
     * The open device and its characteristics, read once as it opened: each read is a binder
     * call, and a session swap makes several. Kept as a pair, so a thread that sees a new device
     * never gets the characteristics of the one before.
     */
    @Nullable
    private volatile Pair<CameraDevice, CameraCharacteristics> mOpenedCharacteristics;

    /**
     * The zoom, as a ratio in the camera's own terms. Held to the active camera's range, and
     * written into every session's requests, so it survives a session change, a lens switch and a
     * reopen.
     */
    private float mZoomRatio = 1f;

    /**
     * If true, the camera is currently open.
     */
    private boolean mIsOpen = false;

    /**
     * Whether a device has opened since the camera was asked to open. One closed while the camera
     * is still wanted, by a lens switch, a reopen for a session or a recovery from a failure, is
     * a camera reopening rather than one still coming up. Main thread.
     */
    private boolean mHasOpened;

    /**
     * Starts the recording asked for while the camera reopens, once it is open again, or null.
     * The view says the camera is open all the while, so a caller has nothing to wait for (#703).
     * Main thread.
     */
    @Nullable
    private Runnable mHeldRecording;

    /**
     * If true, the preview should be paused.
     */
    private boolean mIsPaused = false;

    /**
     * If true, we are currently recording.
     */
    private boolean mIsRecording = false;

    /**
     * Whether the recording is paused. A recorder that has not started yet starts paused, and
     * one built again for the same file starts paused too.
     */
    private boolean mRecordingPaused;

    /**
     * Incremented for every open/close cycle so callbacks from an obsolete camera request can be
     * rejected without disturbing the current device.
     */
    private int mGeneration;

    /** Number of consecutive reopen attempts since the last usable capture session. */
    private int mReopenAttempts;

    /**
     * What went wrong with the device while its sessions are being torn down because of it, or
     * null otherwise. A capture lost in the teardown is reported as this, rather than as one the
     * camera closing called off.
     */
    @Nullable
    private CameraError mDeviceFailure;

    /** Opens the camera again while another client holds it, for a short while. */
    @NonNull private final BusyCameraRetry mBusyRetry;

    /**
     * Whether another CameraView in this process streams a camera beside this one's, which holds
     * every session to the sizes the platform promises cameras streaming together.
     */
    private boolean mBesideOthers;

    /** How this module takes part in the process-wide record of open cameras. */
    private final OpenCameras.Holder mHolder = new OpenCameras.Holder() {
        @Override
        public void onCompanyChanged(boolean hasCompany) {
            mBesideOthers = hasCompany;
            // A recording keeps its session; the one after it is built to fit. A stream is rebuilt
            // like any other session, as master now does for settings.
            if (mCameraDevice != null && mActiveSession != null && !isRecordingSession()
                    && rebuildsSessionForSettings()) {
                setSession(createIdleSession());
            }
        }

        @Override
        public boolean canShare() {
            return mBesideOthers || !isRecordingSession();
        }

        @Override
        public boolean holdsCamera() {
            // Still wanted, whether open, opening, or waiting out a camera changing hands. Every
            // close, refusal and failure that gives the camera up clears it.
            return mIsOpen;
        }
    };

    /**
     * The device {@link #closeCameraResources} or a finished picture last let go of, until it
     * reports onClosed; null once it has. Before API 23 an open waits for it.
     */
    @Nullable
    private CameraDevice mClosingDevice;

    /** What waits for {@link #mClosingDevice} to report onClosed: see {@link #runOnceClosed}. */
    private final List<Runnable> mOnceClosed = new ArrayList<>();

    /**
     * How long an open before API 23 waits for the device before it to close. A little over the
     * 4 s a LEGACY camera's close spends waiting for requests that never finish, the longest a
     * close takes short of a stalled HAL.
     */
    private static final long CLOSE_WAIT_TIMEOUT_MILLIS = 5000;

    /**
     * Generation to open after the previous Camera2 device reports that it has fully closed, or
     * zero when no lens switch is waiting for device release.
     */
    private int mPendingOpenGeneration;

    /** Camera2 device whose onClosed callback is allowed to complete a pending lens switch. */
    @Nullable
    private CameraDevice mPendingCloseDevice;

    /**
     * The session the camera is being closed and opened again for, on a phone where a new session
     * on an open camera crashes it, which the camera starts once it opens; null otherwise.
     */
    @Nullable
    private Session mSessionAfterReopen;

    /** A camera kept open after it was closed, for a picture whose shutter had fired, or null. */
    @Nullable
    private PictureDrain mPictureDrain;

    /** How long a capture waits for the session its format needs before it is failed. */
    private static final long PENDING_PICTURE_TIMEOUT_MILLIS = 5000;

    /**
     * How long the next session waits for the one before it to stop its captures. A HAL whose
     * abort never returns would otherwise leave the camera with no session; going on is safe, as
     * a new camera session closes the one before it.
     */
    @VisibleForTesting
    static final long RETIRE_TIMEOUT_MILLIS = 1000;

    /**
     * How long a new session's auto-exposure and white balance have to settle before a hold keeps
     * whatever they reached, for a camera that never says they settled.
     */
    private static final long SETTLE_TIMEOUT_MILLIS = 1500;

    /**
     * True between a change the still is built around - its format, or whether frames are drawn -
     * and the session built for it being configured.
     */
    private boolean mAwaitingStillSession;

    /** A capture waiting for that session, or null. */
    @Nullable
    private File mPendingPictureFile;

    /**
     * A picture being taken again after the camera closed the photo mode's session under it,
     * which is not taken a third time, or null. Main thread.
     */
    @Nullable
    private File mRetakenPicture;

    /** Fails {@link #mPendingPictureFile} if the session never configures. */
    @Nullable
    private Runnable mPendingPictureTimeout;

    /** A burst waiting for that session, as a capture does, or null. */
    @Nullable
    private Burst mPendingBurst;

    /** Ends {@link #mPendingBurst} if the session never configures. */
    @Nullable
    private Runnable mPendingBurstTimeout;

    private CameraDevice.StateCallback createStateCallback(final int generation) {
        return new CameraDevice.StateCallback() {
            /** Whether this open reached onOpened, after which a disconnect is not a busy camera. */
            private boolean mOpened;

            @Override
            public void onOpened(@NonNull CameraDevice cameraDevice) {
                mOpened = true;
                if (!mIsOpen || generation != mGeneration) {
                    Log.w(TAG, "Ignoring a stale Camera2 open callback");
                    DeviceCloser.close(cameraDevice);
                    return;
                }

                mBusyRetry.cancel();
                mCameraDevice = cameraDevice;
                mHasOpened = true;
                mOpenedCharacteristics =
                        Pair.create(cameraDevice, characteristicsOf(cameraDevice));
                Session reopenedFor = mSessionAfterReopen;
                mSessionAfterReopen = null;
                if (reopenedFor != null) {
                    setSession(reopenedFor);
                    takeHeldRecording();
                } else if (!takeHeldRecording()) {
                    setSession(createIdleSession());
                }
            }

            @Override
            public void onDisconnected(@NonNull CameraDevice cameraDevice) {
                // Disconnected before it opened, the camera was taken by another client while
                // this one was connecting, which is a camera changing hands.
                handleCameraFailure(cameraDevice, generation, "Camera disconnected",
                        !mOpened /* busy */, false /* permanent */, mOpened
                                ? new CameraError.CameraDisconnected("Camera disconnected")
                                : new CameraError.CameraBusy("Camera taken by another client"));
            }

            @Override
            public void onError(@NonNull CameraDevice cameraDevice, int error) {
                handleCameraFailure(cameraDevice, generation,
                        "Camera device error: " + Camera2Module.toString(error),
                        isBusy(error), error == ERROR_CAMERA_DISABLED,
                        Camera2Errors.fromDeviceError(error));
            }

            @Override
            public void onClosed(@NonNull CameraDevice cameraDevice) {
                // A closed camera draws into nothing more, though a camera session it closed with
                // requests under way never reports its own onClosed.
                Retirement retirement = mRetirement;
                if (retirement != null && retirement.mAwaitedClose != null
                        && retirement.mAwaitedClose.getDevice() == cameraDevice) {
                    retirement.finish();
                }
                if (cameraDevice == mClosingDevice) {
                    mClosingDevice = null;
                    runWhatWaitedForTheClose();
                }
                int pendingGeneration = mPendingOpenGeneration;
                if (pendingGeneration == 0 || cameraDevice != mPendingCloseDevice) {
                    return;
                }
                mPendingOpenGeneration = 0;
                mPendingCloseDevice = null;
                if (mIsOpen && pendingGeneration == mGeneration) {
                    openCamera(pendingGeneration);
                }
            }
        };
    }

    @SuppressLint("MissingPermission")
    private void openCamera(int generation) {
        // Before the camera opens, as a lens switch starts it: the stream waits for the session.
        if (mFaceStream == null) {
            restartFaceTracking();
        }
        try {
            mActiveCamera = getActiveCamera();
            // Beside the cameras other views have open where the device streams them together;
            // otherwise opened as ever, the camera service deciding, and tried again while busy.
            mBesideOthers = OpenCameras.claim(mHolder, mActiveCamera, concurrentCameraIds())
                    == OpenCameras.BESIDE;
            if (DEBUG) Log.d(TAG, "Opening camera " + mActiveCamera);
            mCameraManager.openCamera(
                    mActiveCamera, wrapDeviceCallback(createStateCallback(generation)), mHandler);
        } catch (CameraAccessException e) {
            // A camera in use is reported both here and to onError. Retrying moves the generation
            // on, so the onError that follows is ignored as stale.
            if (isBusy(e) && retryWhileBusy()) {
                Log.w(TAG, "Camera " + mActiveCamera + " is in use; trying again", e);
                return;
            }
            failToOpen(e);
        } catch (RuntimeException e) {
            failToOpen(e);
        }
    }

    @MainThread
    private void failToOpen(@NonNull Exception error) {
        mIsOpen = false;
        failHeldRecording("The camera did not open again");
        mBusyRetry.cancel();
        closeCameraResources();
        letCameraGo();
        onCameraError(new IllegalStateException("Failed to open Camera2 device", error));
    }

    /**
     * Opens the camera again shortly, under a new generation, while another client holds it.
     *
     * @return false once the camera has been busy for longer than the retry allows, or when the
     *     camera is no longer wanted
     */
    @MainThread
    private boolean retryWhileBusy() {
        if (!mIsOpen) {
            return false;
        }
        int retryGeneration = ++mGeneration;
        return mBusyRetry.retry(() -> {
            if (mIsOpen && retryGeneration == mGeneration) {
                openCamera(retryGeneration);
            }
        });
    }

    /** Whether a camera refused because another client has it, or has too many others open. */
    static boolean isBusy(int stateCallbackError) {
        return stateCallbackError == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
                || stateCallbackError == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE;
    }

    /** The same, for the refusal openCamera throws, which names these reasons from API 23. */
    static boolean isBusy(@NonNull CameraAccessException error) {
        return Build.VERSION.SDK_INT >= 23
                && (error.getReason() == CameraAccessException.CAMERA_IN_USE
                || error.getReason() == CameraAccessException.MAX_CAMERAS_IN_USE);
    }

    /**
     * Answers a camera that failed or went away.
     *
     * @param busy whether another client refused or took it, which is tried again for a short
     *     while
     * @param permanent whether it refuses however often it is asked, which is reported at once
     * @param error what a capture lost to it, and the app, are told
     */
    private void handleCameraFailure(@NonNull CameraDevice cameraDevice, int generation,
            String message, boolean busy, boolean permanent, @NonNull CameraError error) {
        Log.e(TAG, message);
        if (mPictureDrain != null && mPictureDrain.mDevice == cameraDevice) {
            // A camera that has failed will not deliver the picture it was kept open for.
            mPictureDrain.finish();
        }
        // Off the main thread: a device that failed may be one whose HAL has stalled.
        DeviceCloser.close(cameraDevice);
        if (generation != mGeneration) {
            Log.w(TAG, "Ignoring a stale Camera2 failure callback");
            return;
        }

        if (busy && mIsOpen) {
            closeCameraResources(error);
            if (!retryWhileBusy()) {
                mIsOpen = false;
                failHeldRecording("The camera did not open again");
                letCameraGo();
                onCameraError(new IllegalStateException(message, error));
            }
            return;
        }

        boolean shouldReopen = mIsOpen && !permanent && mReopenAttempts < MAX_REOPEN_ATTEMPTS;
        closeCameraResources(error);
        if (shouldReopen) {
            mReopenAttempts++;
            int retryGeneration = ++mGeneration;
            mHandler.post(() -> {
                if (mIsOpen && retryGeneration == mGeneration) {
                    openCamera(retryGeneration);
                }
            });
        } else if (mIsOpen) {
            mIsOpen = false;
            failHeldRecording("The camera did not open again");
            letCameraGo();
            onCameraError(new IllegalStateException(message, error));
        }
    }

    static String toString(int error) {
        switch (error) {
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
                return "ERROR_CAMERA_DEVICE";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
                return "ERROR_CAMERA_DISABLED";
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
                return "ERROR_CAMERA_IN_USE";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                return "ERROR_CAMERA_SERVICE";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                return "ERROR_MAX_CAMERAS_IN_USE";
        }
        return format(Locale.US, "UNKNOWN_ERROR(%d)", error);
    }

    public Camera2Module(CameraView cameraView) {
        super(cameraView);
        mCameraManager = (CameraManager) getContext().getSystemService(Context.CAMERA_SERVICE);
        mHandler = new Handler(Looper.getMainLooper());
        mBusyRetry = new BusyCameraRetry(mHandler);
        mExtensionSupport = new ExtensionSupport(mCameraManager);
    }

    private void setSession(Session requested) {
        // A session asked for now is newer than one still waiting for the session before it to
        // close: a recording started as a stream comes or goes, say, outranks the session the
        // stream asked for.
        Session waiting = mNextSession;
        mNextSession = null;
        if (waiting != null && waiting != requested) {
            closeSession(waiting);
        }
        if (mRetirement != null && mIsOpen && mCameraDevice != null) {
            // The session before is still letting go of the surfaces this one may want, such as
            // the preview's, so this one waits for it.
            mNextSession = requested;
            return;
        }
        if (mIsOpen && mCameraDevice == null && mSessionAfterReopen != null) {
            // The camera is closing to open again for a session; this newer one takes its place,
            // as it would have followed it on a camera that stays open.
            closeSession(mSessionAfterReopen);
            mSessionAfterReopen = requested;
            return;
        }
        if (!mIsOpen || mCameraDevice == null) {
            if (DEBUG) Log.w(TAG, "Cannot start a session without an open CameraDevice");
            closeSession(requested);
            return;
        }
        final Session session;
        if (isBuiltForAnotherStream(requested) || isBuiltForAnotherPhotoMode(requested)) {
            // Built before a stream or a photo mode came or went, and waited on the session
            // before it. Things as they are now win, or a stream attached in the meantime is
            // quietly dropped.
            closeSession(requested);
            session = newPictureSession();
        } else {
            session = requested;
        }

        try {
            // Clean up any previous sessions
            boolean hasPreviousState = false;
            boolean photoMode = (Build.VERSION.SDK_INT >= 31
                    && (session instanceof ExtensionSession
                            || mActiveSession instanceof ExtensionSession
                            || mRegisteringSession instanceof ExtensionSession));
            CameraCaptureSession captureSession = mCaptureSession;
            mCaptureSession = null;
            List<Session> retired = new ArrayList<>(2);
            if (captureSession != null) {
                hasPreviousState = true;
            }
            if (mRegisteringSession != null) {
                Log.d(TAG, format("%s is replacing %s", session.getClass().getSimpleName(), mRegisteringSession.getClass().getSimpleName()));

                // Restore state from the previous session
                session.setMeteringRectangle(mRegisteringSession.getMeteringRectangle());
                session.setCropRegion(mRegisteringSession.getCropRegion());

                retired.add(mRegisteringSession);
                mRegisteringSession = null;
                hasPreviousState = true;
            }
            if (mActiveSession != null) {
                // Restore state from the previous session
                session.setMeteringRectangle(mActiveSession.getMeteringRectangle());
                session.setCropRegion(mActiveSession.getCropRegion());

                retired.add(mActiveSession);
                mActiveSession = null;
                hasPreviousState = true;
            }
            if (hasPreviousState) {
                boolean reopen = Camera2Quirks.reopensForNewSession(getCameraCharacteristics(),
                        photoMode);
                if (!reopen) {
                    mNextSession = session;
                }
                // Aborting gets the next session configured sooner, but on a few phones it
                // crashes the camera, so there the old session finishes its captures first.
                boolean abort = captureSession != null && !Camera2Quirks.ABORT_CAPTURES_CRASHES
                        .matches(getCameraCharacteristics());
                // Before reopening, so the device closes after the camera session it ran.
                retire(captureSession, retired, abort);
                if (reopen) {
                    reopenFor(session);
                }
                return;
            }

            // Assume this is a brand new session that's never been set up. Claim ownership before
            // initialization so any failure can clean up this exact session.
            mRegisteringSession = session;
            // A lens picked streams the sizes it lists, which can differ from its camera's.
            CameraLens lens = activeLens();
            CameraCharacteristics characteristics = characteristicsOf(
                    lens == null ? getActiveCamera() : lens.getPhysicalCameraId());
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                throw new IllegalStateException("Camera has no stream configuration map");
            }
            mLensGeometry.setCalibration(LensOptics.from(characteristics));
            session.initialize(map);

            if (Build.VERSION.SDK_INT >= 31 && session instanceof ExtensionSession) {
                configureExtensionSession((ExtensionSession) session);
                return;
            }

            // Now, with all of our surfaces, we'll ask for a new session
            createCaptureSession(session, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession cameraCaptureSession) {
                    if (!mIsOpen || mCameraDevice == null || mRegisteringSession != session) {
                        cameraCaptureSession.close();
                        return;
                    }

                    try {
                        mCaptureSession = cameraCaptureSession;
                        mActiveSession = session;
                        if (mRegisteringSession == session) {
                            mRegisteringSession = null;
                        }
                        mReopenAttempts = 0;
                        if (mSettledDevice != mCameraDevice) {
                            mSettledDevice = mCameraDevice;
                            startSettling();
                        } else {
                            // A new session's focus is not held until it is asked again.
                            mFocusTriggered = false;
                        }
                        clampExposureCompensation();
                        // Before the first request goes out, so the preview starts at the zoom it
                        // was asked for rather than showing a frame at 1x first.
                        clampZoomToActiveCamera();
                        applyZoom(session);
                        if (!mIsPaused) {
                            session.onAvailable(mCameraDevice, mCaptureSession);
                        }
                        // The session is configured and targeted, which is the first moment a
                        // capture can succeed.
                        onCameraReady();
                        mAwaitingStillSession = false;
                        capturePendingPicture();
                        startPendingBurst();
                    } catch (CameraAccessException | RuntimeException e) {
                        failSession(session, cameraCaptureSession,
                                "Failed to start " + session.getClass().getSimpleName(), e);
                    }
                }

                @Override
                public void onClosed(@NonNull CameraCaptureSession cameraCaptureSession) {
                    // Posted, as a camera session another thread closed may report it there.
                    mHandler.post(() -> {
                        Retirement retirement = mRetirement;
                        if (retirement != null
                                && retirement.mAwaitedClose == cameraCaptureSession) {
                            retirement.finish();
                        }
                    });
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession cameraCaptureSession) {
                    if (!mIsOpen || mRegisteringSession != session) {
                        cameraCaptureSession.close();
                        return;
                    }
                    if (fallBackFrom(session)) {
                        cameraCaptureSession.close();
                        return;
                    }
                    mAwaitingStillSession = false;
                    cancelPendingPicture(new CameraError.Unknown(
                            "The session for this picture could not be configured"));
                    cancelPendingBurst();
                    failSession(session, cameraCaptureSession,
                            "Failed to configure " + session.getClass().getSimpleName(), null);
                }
            });
        } catch (CameraAccessException | RuntimeException e) {
            if (mRegisteringSession == session && fallBackFrom(session)) {
                Log.w(TAG, "Failed to create capture session", e);
                return;
            }
            failSession(session, null, "Failed to create capture session", e);
        }
    }

    /**
     * Lets go of the sessions the camera is moving on from. Their camera session stops its
     * captures and closes on the closing thread, where aborting them waits for the HAL to flush,
     * which took up to a tenth of a second on the main thread. The sessions' own surfaces are
     * released back here once it has, as the camera may draw into them until then, and then
     * {@link #mNextSession} is built. For a session the camera may still draw into once the abort
     * has returned, that is once the camera session reports it has closed.
     *
     * @param abort whether the captures under way are aborted rather than left to finish
     */
    @MainThread
    private void retire(@Nullable CameraCaptureSession captureSession,
            @NonNull List<Session> sessions, boolean abort) {
        Retirement retirement = new Retirement(sessions);
        mRetirement = retirement;
        mHandler.postDelayed(retirement, RETIRE_TIMEOUT_MILLIS);
        if (captureSession != null && isDrawnIntoAfterAbort(sessions)) {
            // Finished by the camera session's onClosed, which comes once the camera has handed
            // every request back, rather than once close() returns.
            retirement.mAwaitedClose = captureSession;
            DeviceCloser.retire(captureSession, abort, () -> {});
            return;
        }
        DeviceCloser.retire(captureSession, abort, () -> mHandler.post(retirement::finish));
    }

    /** Whether the camera may still draw into any of these sessions once an abort returns. */
    private static boolean isDrawnIntoAfterAbort(@NonNull List<Session> sessions) {
        for (Session session : sessions) {
            if (session.isDrawnIntoAfterAbort()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Runs once the sessions being retired have let go of their surfaces, and at once when none
     * are: when a surface the camera drew into may be closed by whoever owns it.
     */
    @MainThread
    private void runOnceRetired(@NonNull Runnable released) {
        Retirement retirement = mRetirement;
        if (retirement == null) {
            released.run();
        } else {
            retirement.mAfter.add(released);
        }
    }

    /** Builds the session that waited for the one before it, if one still waits. */
    @MainThread
    private void startNextSession() {
        Session next = mNextSession;
        if (next == null) {
            return;
        }
        mNextSession = null;
        setSession(next);
    }

    /**
     * Sessions the camera has moved on from, released once their camera session has stopped on
     * the closing thread, or has closed where they wait for that, or once
     * {@link #RETIRE_TIMEOUT_MILLIS} has passed, whichever is first. As a {@link Runnable}, the
     * timeout.
     */
    private final class Retirement implements Runnable {
        /** The sessions whose surfaces the stopping camera session drew into. */
        @NonNull
        private final List<Session> mSessions;
        /**
         * The camera session whose onClosed, or its camera's, finishes this, for sessions the
         * camera may still draw into once the abort has returned; null where the stop finishes it.
         */
        @Nullable
        CameraCaptureSession mAwaitedClose;
        /** What waits for the surfaces to be let go of, run once they are. */
        @NonNull
        final List<Runnable> mAfter = new ArrayList<>();
        /** Whether {@link #finish} has run, after which neither the timeout nor the thread do. */
        private boolean mFinished;

        Retirement(@NonNull List<Session> sessions) {
            mSessions = sessions;
        }

        @MainThread
        @Override
        public void run() {
            if (!mFinished) {
                Log.w(TAG, "The last session's captures did not stop within "
                        + RETIRE_TIMEOUT_MILLIS + " ms; going on without them");
                finish();
            }
        }

        /** Releases the sessions and builds the one waiting for them. */
        @MainThread
        void finish() {
            if (mFinished) {
                return;
            }
            mFinished = true;
            mHandler.removeCallbacks(this);
            if (mRetirement == this) {
                mRetirement = null;
            }
            // Before the sessions, as an effect draws into surfaces they own, such as a
            // recording's.
            stopLeavingEffects();
            for (Session session : mSessions) {
                closeSession(session);
            }
            for (Runnable after : mAfter) {
                after.run();
            }
            if (mRetirement == null) {
                startNextSession();
            }
        }
    }

    /**
     * Closes the camera and opens it again for a session, as a lens switch does, on a phone where
     * a new session on an open camera crashes or stalls it. The session starts once the camera
     * opens again; the camera is still wanted all the while, so nothing is reported closed.
     */
    @MainThread
    private void reopenFor(@NonNull Session session) {
        CameraDevice device = mCameraDevice;
        if (device == null) {
            mHandler.post(() -> setSession(session));
            return;
        }
        Log.d(TAG, "Opening the camera again for " + session.getClass().getSimpleName());
        mCameraDevice = null;
        mSessionAfterReopen = session;
        int generation = ++mGeneration;
        mPendingOpenGeneration = generation;
        mPendingCloseDevice = device;
        DeviceCloser.close(device);
    }

    /** Whether a session was built beside a stream other than the one attached now. */
    private boolean isBuiltForAnotherStream(@NonNull Session session) {
        if (Build.VERSION.SDK_INT >= 31 && session instanceof ExtensionSession) {
            return mStreamProvider != null;
        }
        if (!(session instanceof PictureSession) || session instanceof VideoSession) {
            return false;
        }
        VideoRecorder.SurfaceProvider builtFor = session instanceof StreamSession
                ? ((StreamSession) session).getSurfaceProvider() : null;
        return builtFor != mStreamProvider;
    }

    /**
     * Whether a session to take pictures in was built for a photo mode other than the one the
     * camera's own processing is to run now.
     */
    private boolean isBuiltForAnotherPhotoMode(@NonNull Session session) {
        if (session instanceof VideoSession || session instanceof StreamSession) {
            return false;
        }
        int builtFor = Build.VERSION.SDK_INT >= 31 && session instanceof ExtensionSession
                ? ((ExtensionSession) session).getPhotoMode() : CameraView.PhotoMode.NONE;
        return builtFor != photoModeForNewSession();
    }

    /**
     * The session to show the preview and take pictures in: through the camera's own photo mode,
     * if one is on and nothing else is attached; beside the attached stream, if one is, with a
     * still output unless this camera has refused one there; and otherwise an ordinary one.
     */
    @NonNull
    private Session newPictureSession() {
        VideoRecorder.SurfaceProvider stream = mStreamProvider;
        if (stream != null) {
            return new StreamSession(
                    this, stream, !mStillBesideStreamRefused.contains(mActiveCamera));
        }
        if (Build.VERSION.SDK_INT >= 31) {
            ExtensionSession extension = newExtensionSession();
            if (extension != null) {
                return extension;
            }
        }
        return new PictureSession(this);
    }

    /**
     * The photo mode a session built now runs through the camera's own processing, or NONE. Only
     * an ordinary session becomes one: a recording or a stream keeps its own.
     */
    @CameraView.PhotoMode
    private int photoModeForNewSession() {
        if (Build.VERSION.SDK_INT < 31 || mIsRecording || mStreamProvider != null) {
            return CameraView.PhotoMode.NONE;
        }
        return getOwnPhotoMode();
    }

    /** A session through the camera's own photo mode, or null while none is to run. */
    @RequiresApi(31)
    @Nullable
    private ExtensionSession newExtensionSession() {
        int photoMode = photoModeForNewSession();
        if (photoMode == CameraView.PhotoMode.NONE) {
            return null;
        }
        try {
            CameraExtensionCharacteristics characteristics =
                    mCameraManager.getCameraExtensionCharacteristics(getActiveCamera());
            return new ExtensionSession(this, photoMode, characteristics);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Unable to read the camera's photo mode", e);
            forgetPhotoMode(photoMode);
            return null;
        }
    }

    /**
     * Configures a session through the camera's own photo mode. One the camera will not
     * configure is forgotten for this camera, and an ordinary session is built in its place.
     */
    @RequiresApi(31)
    private void configureExtensionSession(@NonNull ExtensionSession session)
            throws CameraAccessException {
        CameraDevice device = mCameraDevice;
        if (device == null) {
            throw new IllegalStateException("Camera has no device to configure");
        }
        session.configure(device, new ExtensionSession.Callback() {
            @Override
            public void onConfigured() {
                if (!mIsOpen || mCameraDevice == null || mRegisteringSession != session) {
                    closeSession(session);
                    return;
                }
                try {
                    mActiveSession = session;
                    mRegisteringSession = null;
                    mReopenAttempts = 0;
                    clampExposureCompensation();
                    clampZoomToActiveCamera();
                    applyZoom(session);
                    if (!mIsPaused) {
                        session.start(mCameraDevice);
                    }
                    onCameraReady();
                    mAwaitingStillSession = false;
                    capturePendingPicture();
                    startPendingBurst();
                } catch (CameraAccessException | RuntimeException e) {
                    Log.w(TAG, "The photo mode would not start", e);
                    fallBackFrom(session);
                }
            }

            @Override
            public void onConfigureFailed() {
                if (!mIsOpen || mRegisteringSession != session) {
                    closeSession(session);
                    return;
                }
                Log.w(TAG, "The camera would not configure its photo mode");
                fallBackFrom(session);
            }

            @Override
            public void onClosedByCamera(@Nullable File retake) {
                if (!mIsOpen || mCameraDevice == null || mActiveSession != session) {
                    if (retake != null) {
                        onImageFailed(new CameraError.Cancelled(
                                "The camera closed before the picture was taken"));
                    }
                    return;
                }
                // The mode is built again in a session of its own, and the picture taken in it.
                mActiveSession = null;
                closeSession(session);
                setSession(newPictureSession());
                if (retake != null) {
                    mRetakenPicture = retake;
                    awaitSessionThenCapture(retake);
                }
            }
        });
    }

    /** Stops offering a photo mode the active camera listed but would not run. */
    private void forgetPhotoMode(@CameraView.PhotoMode int photoMode) {
        try {
            mExtensionSupport.forget(getActiveCamera(), photoMode);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Unable to name the camera whose photo mode failed", e);
        }
    }

    @AnyThread
    @Override
    protected boolean offersOwnPhotoMode(@CameraView.PhotoMode int photoMode) {
        try {
            return mExtensionSupport.offers(getActiveCamera(), photoMode);
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its photo modes", e);
            return false;
        }
    }

    /** Asks the extension service about the active camera, once, off the main thread. */
    @MainThread
    @NonNull
    @Override
    protected Callable<Set<Integer>> askOwnPhotoModes() {
        String cameraId;
        try {
            cameraId = getActiveCamera();
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its photo modes", e);
            return Collections::emptySet;
        }
        ExtensionSupport extensionSupport = mExtensionSupport;
        return () -> extensionSupport.photoModes(cameraId);
    }

    @AnyThread
    @Override
    protected boolean ownPhotoModeWritesUltraHdr() {
        if (getOwnPhotoMode() != CameraView.PhotoMode.HDR) {
            return false;
        }
        try {
            return mExtensionSupport.writesUltraHdr(getActiveCamera());
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its HDR's formats", e);
            return false;
        }
    }

    /**
     * Rebuilds the session around the new mode: through the camera's own processing, or an
     * ordinary one, with the frames drawn or not to match.
     *
     * <p>A picture asked for on the line after waits for that session, as it does after a format
     * change. The outgoing session's reader is replaced as the new one is built, so a burst begun
     * there loses its frames, and a picture there is taken in the mode before.</p>
     */
    @MainThread
    @Override
    protected void onPhotoModeChanged() {
        updateFrameEffect();
        mAwaitingStillSession = true;
        restartActiveSession();
    }

    /** Whether a photo mode is on, for the sessions that leave the flash and torch off for it. */
    boolean isInPhotoMode() {
        return isPhotoModeOn();
    }

    /** The flash strategy the requests carry: OFF while a photo mode is on, as it never fires. */
    @NonNull
    CameraView.Flash getEffectiveFlash() {
        return isPhotoModeOn() ? CameraView.Flash.OFF : getFlash();
    }

    /**
     * Builds a session with less in it, for a session the camera would not configure.
     *
     * <p>A motion photo's encoder beside the preview and the still is more than some cameras
     * take, though the tables promise it, and pictures matter more than their clips: such a
     * camera takes pictures without clips from then on.</p>
     *
     * <p>A still beside a stream is more than Camera2 promises below FULL hardware, so a camera
     * that refuses one gets the stream alone, which is how a stream ran before it could have a
     * still. A stream the camera will not take at all - one sized for another lens, say - is let
     * go, leaving the preview, rather than taking the camera down with it.</p>
     *
     * @return whether a session was built in this one's place
     */
    private boolean fallBackFrom(@NonNull Session session) {
        if (Build.VERSION.SDK_INT >= 31 && session instanceof ExtensionSession) {
            // Forgotten first, so the session built in its place is an ordinary one, and
            // background blur goes through the library's own once the camera is ready.
            forgetPhotoMode(((ExtensionSession) session).getPhotoMode());
            if (mActiveSession == session) {
                mActiveSession = null;
            }
            mRegisteringSession = null;
            closeSession(session);
            setSession(newPictureSession());
            return true;
        }
        if (session instanceof PictureSession && ((PictureSession) session).hasMotionSurface()) {
            Log.w(TAG, "The camera will not feed a motion photo beside its preview and still,"
                    + " so pictures are taken without clips");
            refuseMotionPhotos();
            mRegisteringSession = null;
            closeSession(session);
            setSession(newPictureSession());
            return true;
        }
        if (session instanceof VideoSession && ((VideoSession) session).failedToPrepare()) {
            // The recording has been reported as failed. The camera goes back to the preview and
            // pictures it had, rather than failing with the recording.
            mRegisteringSession = null;
            closeSession(session);
            setSession(newPictureSession());
            return true;
        }
        if (Build.VERSION.SDK_INT >= 33 && session instanceof VideoSession
                && mActiveCamera != null && namesStreamUseCase(session, session.getSurfaces())) {
            // A camera that lists a use case may still refuse it beside the session's other
            // streams, which leaves them for the camera to tune, as before they were named.
            Log.w(TAG, "This camera would not take a recording's stream named for it");
            mStreamUseCasesRefused.add(mActiveCamera);
            VideoSession refusedRecording = (VideoSession) session;
            mRegisteringSession = null;
            VideoRecorder.SurfaceProvider stream = refusedRecording.getStream();
            if (refusedRecording.isCarried()) {
                VideoSession.Carried carried = refusedRecording.handOnRecordingToThisCamera();
                closeSession(refusedRecording);
                setSession(carried != null
                        ? new VideoSession(this, carried, stream)
                        : newPictureSession());
                return true;
            }
            refusedRecording.closeForRetry();
            setSession(new VideoSession(this, refusedRecording.getFile(), stream,
                    null /* high speed */));
            return true;
        }
        if (session instanceof VideoSession && ((VideoSession) session).carriesStream()) {
            // The recording matters more than the frames beside it, so it goes ahead without
            // them, as it did before a recording could carry a stream.
            Log.w(TAG, "This camera cannot carry the stream beside a recording; the stream waits"
                    + " for the recording to end");
            if (mActiveCamera != null) {
                mStreamBesideRecordingRefused.add(mActiveCamera);
            }
            VideoSession refusedRecording = (VideoSession) session;
            mRegisteringSession = null;
            // A recording carried through a lens switch is running already, so it is carried
            // on again rather than started over the file; one that cannot be is ended by the
            // close, with what it has.
            if (refusedRecording.isCarried()) {
                VideoSession.Carried carried = refusedRecording.handOnRecordingToThisCamera();
                closeSession(refusedRecording);
                setSession(carried != null
                        ? new VideoSession(this, carried, null /* stream */)
                        : newPictureSession());
                return true;
            }
            refusedRecording.closeForRetry();
            setSession(new VideoSession(this, refusedRecording.getFile(),
                    null /* stream */, null /* high speed */));
            return true;
        }
        if (!(session instanceof StreamSession)) {
            return false;
        }
        StreamSession refused = (StreamSession) session;
        if (refused.hasStillCapture()) {
            Log.w(TAG, "This camera cannot take a picture beside a stream");
            if (mActiveCamera != null) {
                mStillBesideStreamRefused.add(mActiveCamera);
            }
        } else {
            Log.w(TAG, "This camera cannot carry the stream; letting it go");
            if (mStreamProvider == refused.getSurfaceProvider()) {
                mStreamProvider = null;
            }
        }
        mRegisteringSession = null;
        closeSession(session);
        setSession(newPictureSession());
        return true;
    }

    /** One call that asks a device for a session, built in full before it is handed over. */
    private interface ConfigureRequest {
        /** Asks for the session; the platform waits here for the HAL to finish its last one. */
        @AnyThread
        void run() throws CameraAccessException;
    }

    /**
     * Asks a device for a session. A device that has configured a session before asks on the
     * configuring thread, because the platform first waits for the HAL to drain the session
     * before, up to its 5 s timeout, and the main thread can't wait that long. A device's first
     * session has nothing to drain and asks here, as the open always has.
     *
     * <p>The outputs and the configuration are built here, so the other thread reads nothing
     * the main thread owns. A failure comes back here and counts only if the device and the
     * session it was for are still the ones in use: a close or a lens switch meanwhile wins.</p>
     */
    @MainThread
    private void configure(@NonNull CameraDevice device, @NonNull Session session,
            @NonNull ConfigureRequest request) throws CameraAccessException {
        if (device != mSettledDevice) {
            request.run();
            return;
        }
        DeviceCloser.configure(() -> {
            try {
                request.run();
            } catch (CameraAccessException | RuntimeException failure) {
                mHandler.post(() -> {
                    if (!mIsOpen || device != mCameraDevice || session != mRegisteringSession) {
                        return;
                    }
                    if (fallBackFrom(session)) {
                        Log.w(TAG, "Failed to create capture session", failure);
                        return;
                    }
                    failSession(session, null, "Failed to create capture session", failure);
                });
            }
        });
    }

    /**
     * Asks the device for a session, naming a colour space when one was asked for, the dynamic
     * range of any output that streams HDR, and what an output is for where the camera tunes
     * streams by it.
     *
     * <p>All three belong to the session configuration, which means the newer SessionConfiguration
     * form of createCaptureSession. The older call is kept for everything else rather than
     * replaced: it is the path every device this library has ever run on uses, and it has nothing
     * to gain from being rewritten for a feature that is not in play.</p>
     *
     * <p>A slow-motion recording takes a constrained high-speed session instead, which names
     * neither, so it is always sRGB and SDR.</p>
     */
    void createCaptureSession(@NonNull Session session,
            @NonNull CameraCaptureSession.StateCallback callback) throws CameraAccessException {
        CameraDevice device = mCameraDevice;
        if (device == null) {
            throw new IllegalStateException("Camera has no device to configure");
        }
        List<Surface> surfaces = new ArrayList<>(session.getSurfaces());
        if (session.isHighSpeed() && Build.VERSION.SDK_INT >= 23) {
            configure(device, session,
                    () -> HighSpeedCapture.createSession(device, surfaces, callback, mHandler));
            return;
        }
        CameraLens lens = activeLens();
        if (lens != null && Build.VERSION.SDK_INT >= 28) {
            createLensSession(device, session, surfaces, lens.getPhysicalCameraId(), callback);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && hasTenBitOutput(session, surfaces)) {
            createTenBitSession(device, session, surfaces, callback);
            return;
        }
        boolean useCases = Build.VERSION.SDK_INT >= 33 && namesStreamUseCase(session, surfaces);
        ColorSpace.Named named = Build.VERSION.SDK_INT >= 34
                && getColorSpace() != CameraView.ColorSpace.SRGB
                ? namedColorSpace(getColorSpace()) : null;
        if (!useCases && named == null) {
            configure(device, session,
                    () -> device.createCaptureSession(surfaces, callback, mHandler));
            return;
        }

        List<OutputConfiguration> outputs = new ArrayList<>(surfaces.size());
        for (Surface surface : surfaces) {
            OutputConfiguration output = new OutputConfiguration(surface);
            if (useCases && Build.VERSION.SDK_INT >= 33) {
                setStreamUseCase(output, session, surface);
            }
            outputs.add(output);
        }
        SessionConfiguration configuration = new SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, mHandler::post, callback);
        if (named != null && Build.VERSION.SDK_INT >= 34) {
            configuration.setColorSpace(named);
        }
        configure(device, session, () -> device.createCaptureSession(configuration));
    }

    /**
     * Whether any of a session's outputs is for something this camera lets a stream be named
     * for, such as a recording drawn from a renderer's input: its {@link Session#getStreamUseCase}.
     */
    @MainThread
    @RequiresApi(33)
    private boolean namesStreamUseCase(@NonNull Session session,
            @NonNull List<Surface> surfaces) {
        for (Surface surface : surfaces) {
            if (streamUseCaseOf(session, surface) != DEFAULT_STREAM_USE_CASE) {
                return true;
            }
        }
        return false;
    }

    /**
     * What an output is for, if the camera lists it and has not refused a session that named
     * it, or {@link #DEFAULT_STREAM_USE_CASE}.
     */
    @MainThread
    @RequiresApi(33)
    private long streamUseCaseOf(@NonNull Session session, @NonNull Surface surface) {
        long useCase = session.getStreamUseCase(surface);
        if (useCase == DEFAULT_STREAM_USE_CASE || mActiveCamera == null
                || mStreamUseCasesRefused.contains(mActiveCamera)
                || !listsStreamUseCase(getCameraCharacteristics(), useCase)) {
            return DEFAULT_STREAM_USE_CASE;
        }
        return useCase;
    }

    /** Whether a camera lists a stream use case, which it does only from API 33. */
    @RequiresApi(33)
    static boolean listsStreamUseCase(@Nullable CameraCharacteristics characteristics,
            long useCase) {
        if (characteristics == null) {
            return false;
        }
        long[] useCases =
                characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES);
        if (useCases == null) {
            return false;
        }
        for (long listed : useCases) {
            if (listed == useCase) {
                return true;
            }
        }
        return false;
    }

    /** Names what an output is for, where the camera can be told. */
    @MainThread
    @RequiresApi(33)
    private void setStreamUseCase(@NonNull OutputConfiguration output, @NonNull Session session,
            @NonNull Surface surface) {
        long useCase = streamUseCaseOf(session, surface);
        if (useCase != DEFAULT_STREAM_USE_CASE) {
            output.setStreamUseCase(useCase);
        }
    }

    /**
     * Builds a session every output of which streams from one physical lens, in the colour space
     * and dynamic range the other paths here would give it.
     */
    @RequiresApi(28)
    private void createLensSession(@NonNull CameraDevice device, @NonNull Session session,
            @NonNull List<Surface> surfaces, @NonNull String physicalCameraId,
            @NonNull CameraCaptureSession.StateCallback callback) throws CameraAccessException {
        boolean tenBit = Build.VERSION.SDK_INT >= 33 && hasTenBitOutput(session, surfaces);
        List<OutputConfiguration> outputs = new ArrayList<>(surfaces.size());
        for (Surface surface : surfaces) {
            OutputConfiguration output = new OutputConfiguration(surface);
            output.setPhysicalCameraId(physicalCameraId);
            if (tenBit && Build.VERSION.SDK_INT >= 33) {
                setProfile(output, session.getDynamicRangeProfile(surface));
            }
            if (Build.VERSION.SDK_INT >= 33) {
                setStreamUseCase(output, session, surface);
            }
            outputs.add(output);
        }
        SessionConfiguration configuration = new SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, mHandler::post, callback);
        if (!tenBit && Build.VERSION.SDK_INT >= 34
                && getColorSpace() != CameraView.ColorSpace.SRGB) {
            ColorSpace.Named named = namedColorSpace(getColorSpace());
            if (named != null) {
                configuration.setColorSpace(named);
            }
        }
        configure(device, session, () -> device.createCaptureSession(configuration));
    }

    /** Whether any of a session's outputs streams in a 10-bit profile. */
    private static boolean hasTenBitOutput(@NonNull Session session,
            @NonNull List<Surface> surfaces) {
        for (Surface surface : surfaces) {
            if (session.getDynamicRangeProfile(surface) != STANDARD_PROFILE) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds a session some of whose outputs stream HDR.
     *
     * <p>A 10-bit stream is BT.2020, so no other colour space is asked of the session: what the
     * camera writes in HDR is HDR's own.</p>
     */
    @RequiresApi(33)
    private void createTenBitSession(@NonNull CameraDevice device, @NonNull Session session,
            @NonNull List<Surface> surfaces, @NonNull CameraCaptureSession.StateCallback callback)
            throws CameraAccessException {
        if (getColorSpace() != CameraView.ColorSpace.SRGB) {
            Log.w(TAG, "An HDR stream is BT.2020, so this session leaves its colour space alone");
        }
        List<OutputConfiguration> outputs = new ArrayList<>(surfaces.size());
        for (Surface surface : surfaces) {
            OutputConfiguration output = new OutputConfiguration(surface);
            setProfile(output, session.getDynamicRangeProfile(surface));
            setStreamUseCase(output, session, surface);
            outputs.add(output);
        }
        SessionConfiguration configuration = new SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, mHandler::post, callback);
        configure(device, session, () -> device.createCaptureSession(configuration));
    }

    /**
     * Names the profile an output streams in. The library streams in only two, so each is named
     * as the platform's own constant.
     */
    @RequiresApi(33)
    private static void setProfile(@NonNull OutputConfiguration output, long profile) {
        output.setDynamicRangeProfile(profile == DynamicRangeProfiles.HLG10
                ? DynamicRangeProfiles.HLG10 : DynamicRangeProfiles.STANDARD);
    }

    /**
     * The 10-bit profile an HDR preview or recording streams in: HLG, which is what an HDR
     * recording is written as, or {@link #STANDARD_PROFILE} for a camera that has no HLG stream.
     */
    @RequiresApi(33)
    static long hdrProfile(@Nullable CameraCharacteristics characteristics) {
        if (characteristics == null) {
            return STANDARD_PROFILE;
        }
        int[] capabilities =
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        boolean tenBit = false;
        if (capabilities != null) {
            for (int capability : capabilities) {
                if (capability == CameraCharacteristics
                        .REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT) {
                    tenBit = true;
                }
            }
        }
        DynamicRangeProfiles profiles = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
        return tenBit && profiles != null
                && profiles.getSupportedProfiles().contains(DynamicRangeProfiles.HLG10)
                ? DynamicRangeProfiles.HLG10 : STANDARD_PROFILE;
    }

    /**
     * The highest level an HEVC encoder here writes Main 10 at, which is what an HDR recording
     * is encoded as, or 0 where none does.
     */
    static int main10Level() {
        Integer level = sMain10Level;
        if (level == null) {
            level = 0;
            try {
                for (MediaCodecInfo info
                        : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                    if (!info.isEncoder()) {
                        continue;
                    }
                    for (String type : info.getSupportedTypes()) {
                        if (!"video/hevc".equalsIgnoreCase(type)) {
                            continue;
                        }
                        for (MediaCodecInfo.CodecProfileLevel profileLevel
                                : info.getCapabilitiesForType(type).profileLevels) {
                            if (profileLevel.profile
                                    == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) {
                                level = Math.max(level, profileLevel.level);
                            }
                        }
                    }
                }
            } catch (RuntimeException error) {
                Log.w(TAG, "Unable to list the video encoders", error);
            }
            sMain10Level = level;
        }
        return level;
    }

    /** Forgets the encoder level read before, for tests that change the encoders. */
    @VisibleForTesting
    static void resetMain10Level() {
        sMain10Level = null;
    }

    @Override
    public synchronized boolean isDynamicRangeSupported(CameraView.DynamicRange dynamicRange) {
        if (dynamicRange == CameraView.DynamicRange.LOG) {
            // Encoded through the pipeline from the camera's HLG, as an HDR recording drawn
            // through one of the library's own renderers is.
            FrameRenderer renderer = getFrameRenderer();
            return Build.VERSION.SDK_INT >= 34
                    && (renderer == null || renderer instanceof HdrFrameRenderer)
                    && getCameraTextureProvider() == null && isGlAvailable()
                    && HdrEglSurface.isSupported(HdrEglSurface.HLG)
                    && streamsHlgBesideSdr(getCameraCharacteristics())
                    && hdrProfile(getCameraCharacteristics()) != STANDARD_PROFILE
                    && main10Level() > 0;
        }
        if (dynamicRange != CameraView.DynamicRange.HDR) {
            return super.isDynamicRangeSupported(dynamicRange);
        }
        // A recording drawn through a caller's renderer is 8-bit by the time it reaches the
        // encoder; one drawn through the library's own is HLG, where the effect can draw it.
        return Build.VERSION.SDK_INT >= 33
                && (!isDrawingFrames() || (effectCouldDrawHdr()
                        && streamsHlgBesideSdr(getCameraCharacteristics())))
                && hdrProfile(getCameraCharacteristics()) != STANDARD_PROFILE
                && main10Level() > 0;
    }

    @Override
    public synchronized void setDynamicRange(CameraView.DynamicRange dynamicRange) {
        CameraView.DynamicRange before = getDynamicRange();
        super.setDynamicRange(dynamicRange);
        if (getDynamicRange() != before) {
            // Whether an effect takes HDR is decided by the context it was made with, so one
            // that has to change is made again, which restarts the session itself. Log brings
            // a pipeline up, or takes it down, whatever was drawing.
            FrameRenderThread effect = mEffect;
            boolean log = getDynamicRange() == CameraView.DynamicRange.LOG;
            if ((effect != null && effect.isHdrInputAllowed() != allowsHdrEffect())
                    || log != (before == CameraView.DynamicRange.LOG)) {
                runOnMainThread(this::applyFrameEffect);
                return;
            }
            // The preview's dynamic range belongs to its output, which the session is built
            // around.
            restartActiveSession();
        }
    }

    /** Whether an HDR recording is wanted, and this camera can make one. */
    boolean recordsHdr() {
        if (!wantsHlg() || !isDynamicRangeSupported(getDynamicRange())) {
            return false;
        }
        // Through an effect, only where it came up able to draw HLG into the encoder.
        FrameRenderThread effect = mEffect;
        return effect == null || (effect.isHdrInputReady() && effect.canDrawHlgOutput());
    }

    @Override
    public boolean isHdrPreviewSupported() {
        return Build.VERSION.SDK_INT >= 33 && (!isDrawingFrames() || effectCouldDrawHdr())
                && hdrProfile(getCameraCharacteristics()) != STANDARD_PROFILE
                && getHdrStreams().isAvailable();
    }

    /**
     * Whether a preview that streams HDR would be shown as HDR. A log recording's preview is
     * shown through its LUT, in SDR.
     */
    @MainThread
    boolean showsHdrPreview() {
        return getDynamicRange() != CameraView.DynamicRange.LOG && getHdrStreams().isAvailable();
    }

    /** Whether the recording is in log, encoded from the camera's HLG. */
    @MainThread
    boolean recordsLog() {
        return getDynamicRange() == CameraView.DynamicRange.LOG && recordsHdr();
    }

    /** Shows a preview that streams HDR as HDR. */
    @MainThread
    @NonNull
    HdrStreams hdrStreams() {
        return getHdrStreams();
    }

    /** Sizes the preview's buffers for a stream, through resizes; see setPreviewBufferSize. */
    @MainThread
    void sizePreviewBuffer(@NonNull Object owner, @NonNull SurfaceTexture texture, int width,
            int height) {
        setPreviewBufferSize(owner, texture, width, height);
    }

    /** Stops keeping the preview's buffers at a stream's size, once it no longer streams. */
    @MainThread
    void forgetPreviewBufferSize(@NonNull Object owner) {
        clearPreviewBufferSize(owner);
    }

    /**
     * Whether the camera would stream a 10-bit preview of this size beside its largest still in
     * a format. Anything but a clear yes is a no.
     */
    @RequiresApi(33)
    boolean supportsHdrPreview(@NonNull Size previewSize, int stillFormat) {
        CameraDevice device = mCameraDevice;
        CameraCharacteristics characteristics = getCameraCharacteristics();
        long profile = hdrProfile(characteristics);
        if (device == null || characteristics == null || profile == STANDARD_PROFILE) {
            return false;
        }
        ImageReader probeReader = null;
        try {
            StreamConfigurationMap map =
                    characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] stills = map == null ? null : map.getOutputSizes(stillFormat);
            if (stills == null || stills.length == 0) {
                return false;
            }
            Size still = Collections.max(Arrays.asList(stills),
                    new SessionImpl.CameraSurface.CompareSizesByArea());
            probeReader = ImageReader.newInstance(
                    still.getWidth(), still.getHeight(), stillFormat, 1);
            OutputConfiguration preview =
                    new OutputConfiguration(previewSize, SurfaceTexture.class);
            setProfile(preview, profile);
            List<OutputConfiguration> outputs = Arrays.asList(
                    preview, new OutputConfiguration(probeReader.getSurface()));
            SessionConfiguration configuration = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, mHandler::post,
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(@NonNull CameraCaptureSession session) {}
                        @Override public void onConfigureFailed(@NonNull CameraCaptureSession session) {}
                    });
            return device.isSessionConfigurationSupported(configuration);
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera could not confirm an HDR preview", error);
            return false;
        } finally {
            if (probeReader != null) {
                probeReader.close();
            }
        }
    }

    private void failSession(Session session, @Nullable CameraCaptureSession captureSession,
            String message, @Nullable Throwable cause) {
        Log.e(TAG, message, cause);
        boolean ownsSession = mRegisteringSession == session || mActiveSession == session
                || (captureSession != null && mCaptureSession == captureSession);
        if (captureSession != null) {
            captureSession.close();
        }
        if (!ownsSession) {
            closeSession(session);
            return;
        }
        if (mCaptureSession == captureSession) {
            mCaptureSession = null;
        }
        if (mRegisteringSession == session) {
            mRegisteringSession = null;
        }
        if (mActiveSession == session) {
            mActiveSession = null;
        }
        closeSession(session);
        if (mIsOpen) {
            mIsOpen = false;
            mGeneration++;
            closeCameraResources();
            letCameraGo();
            onCameraError(new IllegalStateException(message, cause));
        }
    }

    private void closeSession(@Nullable Session session) {
        if (session == null) {
            return;
        }
        try {
            session.close();
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to close Camera2 session resources", e);
        }
    }

    /** Tears down the device and its sessions, reporting what they lose as {@code error}. */
    private void closeCameraResources(@NonNull CameraError error) {
        mDeviceFailure = error;
        try {
            closeCameraResources();
        } finally {
            mDeviceFailure = null;
        }
    }

    /**
     * The error for a capture the camera's closing loses: what went wrong with the device, if
     * that is why it is closing, or a capture called off.
     */
    @NonNull
    CameraError closedError() {
        CameraError failure = mDeviceFailure;
        return failure != null ? failure
                : new CameraError.Cancelled("The camera closed before the capture finished");
    }

    private void closeCameraResources() {
        CameraCaptureSession captureSession = mCaptureSession;
        Session registeringSession = mRegisteringSession;
        Session activeSession = mActiveSession;
        CameraDevice cameraDevice = mCameraDevice;
        List<Session> sessions = new ArrayList<>(2);
        if (registeringSession != null) {
            sessions.add(registeringSession);
        }
        if (activeSession != null && activeSession != registeringSession) {
            sessions.add(activeSession);
        }
        // Retired as a swap retires it: stopping a camera that had only just started held the
        // main thread for about a tenth of a second. A failed device answers at once, and what
        // its sessions lose is reported as its failure, so they close here instead; so do
        // sessions this does not know how to fail the captures of.
        boolean retiring = captureSession != null && cameraDevice != null
                && mDeviceFailure == null && retiresOnClose(sessions);
        if (retiring) {
            for (Session session : sessions) {
                if (session instanceof PictureSession) {
                    // A picture whose shutter has not fired fails as the camera closes.
                    ((PictureSession) session).abandonPictures();
                }
            }
            // While the device is still the open one, whose characteristics are kept. Its
            // queued requests finish as they always have, unless it is a LEGACY camera.
            retire(captureSession, sessions, abortsBeforeClosing(getCameraCharacteristics()));
        } else if (mRetirement == null) {
            // Before the session, as the current effect is in close().
            stopLeavingEffects();
        }
        mCaptureSession = null;
        mRegisteringSession = null;
        mActiveSession = null;
        mCameraDevice = null;
        dropSessionAfterReopen();

        if (!retiring) {
            if (captureSession != null) {
                if (cameraDevice != null && abortsBeforeClosing(cameraDevice)) {
                    abortCapturesBeforeClosing(captureSession);
                }
                try {
                    captureSession.close();
                } catch (RuntimeException e) {
                    Log.e(TAG, "Failed to close Camera2 capture session", e);
                }
            }
            closeSession(registeringSession);
            if (activeSession != registeringSession) {
                closeSession(activeSession);
            }
        }
        if (cameraDevice != null) {
            // Off the main thread, and not waited for: closing returns only once the HAL has torn
            // the device down, which a stalled one never does. A lens switch waits for onClosed.
            // A session retired above closes first, on the same thread.
            mClosingDevice = cameraDevice;
            DeviceCloser.close(cameraDevice);
        }
        mIsPaused = false;
        mIsRecording = false;
    }

    /**
     * Whether a closing session is aborted first: on a LEGACY camera, except on a phone whose
     * camera crashes on an abort, which closes as before, as it swaps sessions without one.
     */
    @AnyThread
    private boolean abortsBeforeClosing(@NonNull CameraDevice device) {
        return abortsBeforeClosing(characteristicsOf(device));
    }

    /** Whether a closing session of a camera with these characteristics is aborted first. */
    @AnyThread
    private static boolean abortsBeforeClosing(@Nullable CameraCharacteristics characteristics) {
        return isLegacy(characteristics)
                && !Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(characteristics);
    }

    /**
     * Whether closing sessions can wait for their camera session to stop: preview and picture
     * sessions, whose pictures can be failed as the camera closes, as a close promises.
     */
    @MainThread
    private static boolean retiresOnClose(@NonNull List<Session> sessions) {
        for (Session session : sessions) {
            if (!(session instanceof PreviewSession)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A camera's characteristics: the open device's as they were read when it opened, any other
     * camera's from the camera service, which answers each read with a binder call.
     */
    @AnyThread
    @NonNull
    private CameraCharacteristics characteristicsOf(@NonNull String cameraId)
            throws CameraAccessException {
        Pair<CameraDevice, CameraCharacteristics> opened = mOpenedCharacteristics;
        if (opened != null && opened.second != null && opened.first == mCameraDevice
                && opened.first.getId().equals(cameraId)) {
            return opened.second;
        }
        return mCameraManager.getCameraCharacteristics(cameraId);
    }

    /** A device's characteristics read from the camera service, or null when they cannot be. */
    @AnyThread
    @Nullable
    private CameraCharacteristics characteristicsOf(@NonNull CameraDevice device) {
        try {
            return mCameraManager.getCameraCharacteristics(device.getId());
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its characteristics", e);
            return null;
        }
    }

    /**
     * Whether a camera is LEGACY: the old camera HAL behind the framework's shim, which draws each
     * frame into the session's surfaces itself, on a GL thread of its own.
     */
    @AnyThread
    private static boolean isLegacy(@Nullable CameraCharacteristics characteristics) {
        Integer level = characteristics == null
                ? null : characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        return level != null && level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
    }

    /**
     * Runs once a LEGACY camera that is closing reports onClosed, and at once otherwise.
     *
     * <p>The shim may be drawing one last frame as the camera closes, and the view's texture
     * going from under it puts the device in error. Its close no longer waits on that, but the
     * error is still logged and reported to a device being let go. If onClosed never comes, as
     * from a stalled HAL, it runs after {@link #CLOSE_WAIT_TIMEOUT_MILLIS} anyway.</p>
     *
     * <p>A session being retired as the camera closes draws into the texture until it stops, so
     * that is waited for first.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Override
    protected void runOnceClosed(@NonNull Runnable closed) {
        if (mRetirement != null) {
            runOnceRetired(() -> runOnceClosed(closed));
            return;
        }
        CameraDevice closing = mClosingDevice;
        if (closing == null || !isLegacy(characteristicsOf(closing))) {
            closed.run();
            return;
        }
        mOnceClosed.add(closed);
        mHandler.postDelayed(() -> {
            if (mOnceClosed.remove(closed)) {
                Log.w(TAG, "The camera never reported closing; letting its surfaces go anyway");
                closed.run();
            }
        }, CLOSE_WAIT_TIMEOUT_MILLIS);
    }

    /** Runs what waited for the closing device to report onClosed. */
    @MainThread
    private void runWhatWaitedForTheClose() {
        List<Runnable> waiting = new ArrayList<>(mOnceClosed);
        mOnceClosed.clear();
        for (Runnable closed : waiting) {
            closed.run();
        }
    }

    /**
     * Stops a LEGACY camera's session drawing before its surfaces are released, as a session swap
     * does.
     *
     * <p>A closed session still finishes the requests it has queued, and the shim draws each into
     * surfaces released straight after. The shim then puts the device in error, and its close
     * waits 4 s for those requests. Aborted, they are neither drawn nor waited for. The shim's
     * abort is the framework's own code rather than the HAL's flush.</p>
     */
    @MainThread
    private static void abortCapturesBeforeClosing(@NonNull CameraCaptureSession session) {
        try {
            session.stopRepeating();
            session.abortCaptures();
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Failed to abort the captures of a closing session", e);
        }
    }

    /**
     * Closes the camera as {@link #closeCameraResources} does, except under a picture whose
     * shutter has fired, which the camera stays open for. See {@link ICameraModule#close}.
     *
     * <p>Only for a camera being put away. One that has failed will not deliver the picture, and
     * is closed outright.</p>
     */
    private void closeCameraFinishingPicture(@Nullable FrameRenderThread effect) {
        CameraCaptureSession captureSession = mCaptureSession;
        Session activeSession = mActiveSession;
        CameraDevice cameraDevice = mCameraDevice;
        if (!isFinishingPicture()) {
            if (effect != null) {
                effect.stop();
            }
            closeCameraResources();
            return;
        }
        if (mPictureDrain != null) {
            mPictureDrain.finish();
        }
        dropSessionAfterReopen();
        Session registeringSession = mRegisteringSession;
        mCaptureSession = null;
        mRegisteringSession = null;
        mActiveSession = null;
        mCameraDevice = null;
        if (registeringSession != activeSession) {
            closeSession(registeringSession);
        }
        mPictureDrain = new PictureDrain(cameraDevice, captureSession,
                (PictureSession) activeSession, effect);
        mPictureDrain.start();
        mIsPaused = false;
        mIsRecording = false;
    }

    /** Gives up the session a reopening camera was to start, for a camera no longer opening. */
    @MainThread
    private void dropSessionAfterReopen() {
        Session session = mSessionAfterReopen;
        mSessionAfterReopen = null;
        closeSession(session);
    }

    /** Whether the open camera is finishing a picture whose shutter has fired. */
    private boolean isFinishingPicture() {
        return mCameraDevice != null && mCaptureSession != null
                && mActiveSession instanceof PictureSession
                && ((PictureSession) mActiveSession).isFinishingPicture();
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override
    public void open() {
        if (mIsOpen) {
            return;
        }
        // Brought back up if a renderer is still set, since close() took it down: an app that
        // sets a renderer once and then rotates the screen expects it to still be there.
        if (mEffect == null && !mGlUnavailable) {
            reconcileFrameEffect();
        }
        closeCameraResources();
        mIsOpen = true;
        mHasOpened = false;
        mReopenAttempts = 0;
        mBusyRetry.cancel();
        mPendingOpenGeneration = 0;
        mPendingCloseDevice = null;
        int generation = ++mGeneration;
        if (mPictureDrain != null) {
            // The device this opens may be the one still finishing a picture, so it waits for
            // that one to close, as a lens switch does.
            mPendingOpenGeneration = generation;
            mPendingCloseDevice = mPictureDrain.mDevice;
        } else if (Build.VERSION.SDK_INT < 23 && mClosingDevice != null) {
            openOnceClosed(generation, mClosingDevice);
        } else {
            openCamera(generation);
        }
    }

    /**
     * Opens the camera once a device still closing reports onClosed.
     *
     * <p>Before API 23 the camera service turns away a second client of a camera that still has
     * one, where later versions evict the first, so an open straight after a close is refused
     * until that close ends. If onClosed never comes, as from a stalled HAL, the camera opens
     * anyway after {@link #CLOSE_WAIT_TIMEOUT_MILLIS}, and is refused and tried again as it was
     * before it waited, rather than left opening with no end.</p>
     */
    @MainThread
    private void openOnceClosed(int generation, @NonNull CameraDevice closing) {
        mPendingOpenGeneration = generation;
        mPendingCloseDevice = closing;
        mHandler.postDelayed(() -> {
            if (mIsOpen && generation == mGeneration && mPendingOpenGeneration == generation
                    && mPendingCloseDevice == closing) {
                Log.w(TAG, "The camera before never reported closing; opening anyway");
                mPendingOpenGeneration = 0;
                mPendingCloseDevice = null;
                openCamera(generation);
            }
        }, CLOSE_WAIT_TIMEOUT_MILLIS);
    }

    @Override
    public void close() {
        mAwaitingStillSession = false;
        cancelPendingPicture(new CameraError.Cancelled("The camera closed before the picture"));
        cancelPendingBurst();
        stopSegmentation();
        closeFaceStream();
        FrameRenderThread effect = mEffect;
        mEffect = null;
        // A picture past its shutter may be one the effect is still to draw, so the effect is
        // then stopped as the camera finishes with it.
        boolean finishing = isFinishingPicture();
        if (effect != null && !finishing) {
            // Before the session, because it is drawing into surfaces the session owns and
            // stopping it blocks until it has.
            effect.stop();
        }
        mIsOpen = false;
        mHasOpened = false;
        failHeldRecording("The camera closed before it was open again");
        mReopenAttempts = 0;
        mBusyRetry.cancel();
        mPendingOpenGeneration = 0;
        mPendingCloseDevice = null;
        mIsFocusPending = false;
        mGeneration++;
        closeCameraFinishingPicture(finishing ? effect : null);
        letCameraGo();
    }

    /** Takes this module's camera off the process-wide record, once it is closed for good. */
    @MainThread
    private void letCameraGo() {
        OpenCameras.release(mHolder);
        mBesideOthers = false;
    }

    /**
     * The sets of cameras this device can stream at the same time, which are none before API 30
     * and wherever the device cannot say.
     */
    @NonNull
    private Collection<? extends Collection<String>> concurrentCameraIds() {
        if (Build.VERSION.SDK_INT < 30) {
            return Collections.emptySet();
        }
        try {
            return mCameraManager.getConcurrentCameraIds();
        } catch (CameraAccessException | RuntimeException error) {
            Log.w(TAG, "Unable to ask which cameras can stream together", error);
            return Collections.emptySet();
        }
    }

    /**
     * True where one of the device's concurrent sets holds this view's camera and the one a view
     * set to {@code other} would open. Both then stream and record at the concurrent sizes, which
     * is what the record of open cameras arranges once the second view opens.
     */
    @MainThread
    @Override
    public boolean canStreamWith(@NonNull CameraView.LensFacing other) {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        try {
            boolean front = other == CameraView.LensFacing.FRONT;
            if (front == isUsingFrontFacingCamera()) {
                return false;
            }
            String mine = getActiveCamera();
            // The camera setLensFacing() would pick, so the answer is about the camera that
            // second view really opens.
            String theirs = preferredCamera(getAvailableCameraIds(), front
                    ? CameraCharacteristics.LENS_FACING_FRONT
                    : CameraCharacteristics.LENS_FACING_BACK);
            if (theirs == null || theirs.equals(mine)) {
                return false;
            }
            for (Collection<String> set : concurrentCameraIds()) {
                if (set.contains(mine) && set.contains(theirs)) {
                    return true;
                }
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Unable to ask which cameras can stream together", e);
        }
        return false;
    }

    /**
     * Whether another CameraView streams a camera beside this one, which holds the sessions to
     * the sizes promised to cameras streaming together.
     */
    boolean isBesideOtherCameras() {
        return mBesideOthers;
    }

    @Override
    public boolean hasFrontFacingCamera() {
        try {
            for (String cameraId : mCameraManager.getCameraIdList()) {
                if (isFrontFacing(cameraId)) return true;
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to query camera", e);
        }
        return false;
    }

    @Override
    public boolean isUsingFrontFacingCamera() {
        try {
            return isFrontFacing(getActiveCamera());
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to query camera", e);
        }
        return false;
    }

    /**
     * Whether the active camera is built in, rather than one plugged in, whose lens points
     * wherever it was put.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @Override
    protected boolean isLensInDevice() {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        try {
            Integer facing = characteristicsOf(getActiveCamera())
                    .get(CameraCharacteristics.LENS_FACING);
            return facing == null || facing != CameraCharacteristics.LENS_FACING_EXTERNAL;
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to query camera", e);
        }
        return true;
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override
    public void toggleCamera() {
        try {
            String[] cameraIds = getAvailableCameraIds();
            if (cameraIds.length < 2) {
                Log.w(TAG, "Cannot toggle camera: only one camera is available");
                return;
            }

            String activeCamera = getActiveCamera();
            int position = 0;
            while (position < cameraIds.length && !cameraIds[position].equals(activeCamera)) {
                position++;
            }

            switchCamera(cameraIds[(position + 1) % cameraIds.length]);
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to toggle camera", e);
        }
    }

    @Override
    @SuppressLint("MissingPermission")
    public void setLensFacing(CameraView.LensFacing lensFacing) {
        try {
            String matchingCamera = preferredCamera(getAvailableCameraIds(),
                    toCamera2(lensFacing));
            if (matchingCamera == null) {
                Log.w(TAG, "No camera found for lens facing " + lensFacing);
                return;
            }
            if (matchingCamera.equals(getActiveCamera())) {
                return;
            }

            switchCamera(matchingCamera);
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to change lens facing", e);
        }
    }

    @NonNull
    @Override
    public CameraView.LensFacing getLensFacing() {
        try {
            Integer facing = characteristicsOf(getActiveCamera())
                    .get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                return CameraView.LensFacing.FRONT;
            }
            if (facing != null && Build.VERSION.SDK_INT >= 23
                    && facing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                return CameraView.LensFacing.EXTERNAL;
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to query camera", e);
        }
        return CameraView.LensFacing.BACK;
    }

    @Override
    public boolean hasCamera(@NonNull CameraView.LensFacing lensFacing) {
        try {
            return preferredCamera(getAvailableCameraIds(), toCamera2(lensFacing)) != null;
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to query cameras", e);
            return false;
        }
    }

    /**
     * The Camera2 lens facing for ours. A camera plugged into the device reports
     * LENS_FACING_EXTERNAL from API 23; before it there is no such camera, and -1 matches none.
     */
    private static int toCamera2(@NonNull CameraView.LensFacing lensFacing) {
        switch (lensFacing) {
            case FRONT:
                return CameraCharacteristics.LENS_FACING_FRONT;
            case EXTERNAL:
                return Build.VERSION.SDK_INT >= 23
                        ? CameraCharacteristics.LENS_FACING_EXTERNAL : -1;
            case BACK:
            default:
                return CameraCharacteristics.LENS_FACING_BACK;
        }
    }

    /**
     * True where a recording can be carried on through a lens switch: GL runs, to turn the next
     * camera's frames to the file's tag, and there is another camera, which this one is not
     * streaming beside another view's. During a recording, once it has started and while it is
     * not stopping, and for an SDR recording at an ordinary rate; asked before one, for the
     * settings the next one would start with.
     *
     * <p>Slow motion is refused because its session has room for nothing between the camera and
     * the recorder, and front cameras rarely record at its rate. Beside another view's camera,
     * the other lens may be the one that view has open.</p>
     *
     * <p>An HDR recording is carried where a renderer draws it in HLG into an
     * {@link HlgRecorder}: through an effect, or through a renderer of its own
     * ({@link #drawsOwnHdrRecording}). The next camera's HLG frames are drawn into the same
     * 10-bit file, or its SDR frames moved into HLG where it streams none. One the camera writes
     * straight into MediaRecorder, where GL can't draw HLG, waits for the recording.</p>
     */
    @MainThread
    @Override
    public boolean isLensSwitchWhileRecordingSupported() {
        if (!mIsOpen || mBesideOthers || !isGlAvailable() || !hasAnotherCamera()) {
            return false;
        }
        if (mIsRecording) {
            VideoSession holder = recordingSession();
            return holder != null && holder.canHandOn();
        }
        return getSlowMotionFrameRate() == 0 && (!recordsHdr() || drawsHdrRecordingInHlg());
    }

    /**
     * Whether an HDR recording started now would be drawn in HLG into an {@link HlgRecorder}:
     * through the effect, which draws HLG wherever it lets the module record HDR, or through a
     * renderer of the recording's own.
     */
    @MainThread
    private boolean drawsHdrRecordingInHlg() {
        return Build.VERSION.SDK_INT >= 34 && (mEffect != null || drawsOwnHdrRecording());
    }

    /** Whether there is a camera besides the one in use, which a switch would open. */
    @AnyThread
    private boolean hasAnotherCamera() {
        try {
            return getAvailableCameraIds().length > 1;
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Unable to list the cameras", e);
            return false;
        }
    }

    /**
     * The session holding the recording in progress, wherever it is on its way to running: one
     * carried through a lens switch waits for the next camera to open.
     */
    @MainThread
    @Nullable
    private VideoSession recordingSession() {
        for (Session session : new Session[] {
                mActiveSession, mRegisteringSession, mSessionAfterReopen, mNextSession}) {
            if (session instanceof VideoSession && ((VideoSession) session).holdsRecording()) {
                return (VideoSession) session;
            }
        }
        return null;
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    private void switchCamera(String cameraId) {
        // Taken before the camera closes, which would otherwise end the recording. The view asks
        // for a switch during a recording only where it is carried on, so one that cannot be
        // after all, as where GL fails to start now, leaves the recording on this camera.
        VideoSession.Carried carried = null;
        if (mIsRecording) {
            VideoSession holder = isLensSwitchWhileRecordingSupported() ? recordingSession() : null;
            carried = holder == null ? null : holder.handOnRecording();
            if (carried == null) {
                Log.w(TAG, "The recording cannot be carried on to another camera; staying");
                return;
            }
            if (mNextSession == holder) {
                // Handed on, it is never to be built.
                mNextSession = null;
                closeSession(holder);
            }
        }
        boolean shouldReopen = mIsOpen;
        CameraDevice deviceToClose = mCameraDevice;
        if (deviceToClose == null && mPictureDrain != null) {
            // Still finishing a picture from before, and not to be opened over.
            deviceToClose = mPictureDrain.mDevice;
        }
        if (deviceToClose == null && carried != null && mClosingDevice != null) {
            // A switch already on its way: the camera before may still be writing into the
            // recorder's surface, which the next camera's frames are drawn into once it lets go.
            deviceToClose = mClosingDevice;
        }
        boolean mustAwaitDeviceClose = deviceToClose != null;
        mIsOpen = false;
        mReopenAttempts = 0;
        mBusyRetry.cancel();
        mPendingOpenGeneration = 0;
        mPendingCloseDevice = null;
        mGeneration++;
        // The picture keeps the lens it was exposed on, and the new lens opens once it is in.
        closeCameraFinishingPicture(null);
        if (carried != null) {
            // Still recording, into the session the next camera opens with.
            mIsRecording = true;
        }
        mActiveCamera = cameraId;
        clampZoomToActiveCamera();
        restartSegmentation();
        restartFaceTracking();
        if (shouldReopen) {
            mIsOpen = true;
            if (carried != null) {
                mSessionAfterReopen = new VideoSession(this, carried, streamBesideRecording());
            }
            int nextGeneration = ++mGeneration;
            if (mustAwaitDeviceClose) {
                mPendingOpenGeneration = nextGeneration;
                mPendingCloseDevice = deviceToClose;
            } else {
                openCamera(nextGeneration);
            }
        }
    }

    @Override
    public void focus(Rect focus, Rect metering) {
        if (!hasLiveSession()) {
            if (DEBUG) Log.w(TAG, "Cannot focus. No capture session.");
            return;
        }

        if (mActiveSession == null) {
            if (DEBUG) Log.w(TAG, "Cannot focus. No active session.");
            return;
        }

        if (mCameraDevice == null) {
            if (DEBUG) Log.w(TAG, "Cannot focus. No camera device.");
            return;
        }

        try {
            // A fixed-focus camera, as many front cameras are, still meters where it is asked.
            // Only the focus is left out, and with it the report, since no focus will answer it.
            boolean focusable = supportsFocus(getActiveCamera());
            if (!focusable && !supportsMetering(getActiveCamera())) {
                Log.w(TAG, "Neither focus nor metering is available on this camera");
                return;
            }

            if (mActiveSession == null) {
                Log.w(TAG, "No active session available");
                return;
            }

            // The metering Rect spans -1000 to 1000 across the region the preview shows: the crop
            // region when zoom crops, and otherwise the whole active array.
            Rect region = previewedRegion();
            if (region == null) {
                Log.w(TAG, "Unable to load the active array size");
                return;
            }
            mFocusedArea = new Rect(metering);
            resize(metering, region);

            // Now we can update our request
            mActiveSession.setMeteringRectangle(new MeteringRectangle(metering, MeteringRectangle.METERING_WEIGHT_MAX));
            if (isFocusManual()) {
                // Focused by hand, a tap meters but the lens stays where the app put it, so there
                // is no focus to report or wait for.
                if (!mIsPaused) {
                    mActiveSession.onInvalidate(mCameraDevice, mCaptureSession);
                }
                return;
            }
            // Watched before the request goes out, because the result that answers it can arrive
            // on the very first frame the new request produces.
            mIsFocusPending = focusable;
            // A held focus lets go for the new point, and holds again once it is there.
            boolean held = holdsFocus() && mFocusTriggered;
            if (held) {
                triggerFocus(false);
            }
            if (!mIsPaused) {
                invalidateActiveSession();
            }
            if (held) {
                triggerFocus(true);
            }
            if (focusable) {
                onFocusRequested(focus);
            }
        } catch (CameraAccessException | RuntimeException e) {
            // Crashes if the Camera is interacted with while still loading
            Log.e(TAG, "Failed to focus", e);
        }
    }

    /**
     * Resizes a Rect from its original span of -1000 to 1000 onto a region of the active array.
     */
    private static void resize(Rect metering, Rect region) {
        // We can calculate the new width by scaling it to its new dimensions
        int newWidth = metering.width() * region.width() / 2000;
        int newHeight = metering.height() * region.height() / 2000;

        // Then we calculate how far from the top/left corner it should be
        int leftOffset = region.left + (metering.left + 1000) * region.width() / 2000;
        int topOffset = region.top + (metering.top + 1000) * region.height() / 2000;

        // And now we can resize the Rect to its new dimensions
        metering.left = leftOffset;
        metering.top = topOffset;
        metering.right = metering.left + newWidth;
        metering.bottom = metering.top + newHeight;
    }

    @Override
    public void setZoomRatio(float zoomRatio) {
        Range<Float> range = zoomRange();
        float clamped = ZoomMath.clamp(zoomRatio, range.getLower(), range.getUpper());
        if (clamped == mZoomRatio) {
            // Every session already carries it, which spares a pinch held at either end of the
            // range from reissuing the same request on every frame.
            return;
        }
        mZoomRatio = clamped;
        onZoomChanged(clamped);

        if (!hasLiveSession()) {
            if (DEBUG) Log.w(TAG, "No active session available");
            return;
        }

        try {
            applyZoom(mActiveSession);
            if (!mIsPaused) {
                invalidateActiveSession();
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to zoom", e);
        }
    }

    @Override
    public float getZoomRatio() {
        return mZoomRatio;
    }

    @Override
    public float getMinZoomRatio() {
        return zoomRange().getLower();
    }

    @Override
    public float getMaxZoomRatio() {
        return zoomRange().getUpper();
    }

    @NonNull
    @Override
    public float[] getZoomPresets() {
        CameraLens lens = activeLens();
        if (lens != null) {
            return new float[] {lens.getZoomRatio()};
        }
        Range<Float> range = zoomRange();
        try {
            return zoomPresets(mCameraManager, getActiveCamera(),
                    range.getLower(), range.getUpper());
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its lenses", e);
            return ZoomMath.presets(range.getLower(), range.getUpper(), new float[0], false);
        }
    }

    /**
     * The zoom stops a camera's lenses suggest. See {@link ZoomMath#presets}.
     *
     * <p>Public for the CameraX backend, which reaches the same characteristics through the camera
     * id underneath it.</p>
     *
     * @param cameraId the camera a zoom ratio of 1 belongs to, which on a phone with several lenses
     *     is the logical camera standing for all of them
     */
    @NonNull
    public static float[] zoomPresets(@NonNull CameraManager cameraManager,
            @NonNull String cameraId, float minRatio, float maxRatio)
            throws CameraAccessException {
        float[] presets = zoomPresets(
                cameraId, cameraManager::getCameraCharacteristics, minRatio, maxRatio);
        if (presets == null) {
            throw new CameraAccessException(CameraAccessException.CAMERA_ERROR,
                    "Camera " + cameraId + " has no characteristics");
        }
        return presets;
    }

    /**
     * The zoom stops as {@link #zoomPresets(CameraManager, String, float, float)} finds them,
     * with the characteristics read from the given source, such as the CameraX backend's cache.
     *
     * @return null where the camera's own characteristics can't be read now
     */
    @Nullable
    public static float[] zoomPresets(@NonNull String cameraId,
            @NonNull CharacteristicsSource source, float minRatio, float maxRatio)
            throws CameraAccessException {
        CameraCharacteristics characteristics = source.get(cameraId);
        if (characteristics == null) {
            return null;
        }
        List<CameraCharacteristics> lenses = new ArrayList<>();
        for (String physicalId : physicalCameraIds(characteristics)) {
            CameraCharacteristics lens;
            try {
                lens = source.get(physicalId);
            } catch (CameraAccessException | IllegalArgumentException e) {
                // One lens that cannot be read costs its own stop, not the others'.
                Log.w(TAG, "Unable to inspect physical camera " + physicalId, e);
                continue;
            }
            if (lens != null) {
                lenses.add(lens);
            }
        }
        return zoomPresets(characteristics, lenses, minRatio, maxRatio);
    }

    /**
     * The zoom stops a camera and the physical lenses behind it suggest.
     *
     * @param lenses the physical cameras behind a logical one, or none for a single lens
     */
    @NonNull
    static float[] zoomPresets(@NonNull CameraCharacteristics characteristics,
            @NonNull List<CameraCharacteristics> lenses, float minRatio, float maxRatio) {
        float focalLength = defaultFocalLength(characteristics);
        float sensorWidth = sensorWidth(characteristics);
        List<Float> lensStops = new ArrayList<>();
        for (CameraCharacteristics lens : lenses) {
            float[] focalLengths =
                    lens.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            if (focalLengths == null) {
                continue;
            }
            for (float lensFocalLength : focalLengths) {
                lensStops.add(ZoomMath.lensStop(
                        lensFocalLength, sensorWidth(lens), focalLength, sensorWidth));
            }
        }

        float[] stops = new float[lensStops.size()];
        for (int i = 0; i < stops.length; i++) {
            stops[i] = lensStops.get(i);
        }
        return ZoomMath.presets(minRatio, maxRatio, stops, ZoomMath.canCropTo2x(
                largestSensorWidth(characteristics), largestPictureWidth(characteristics)));
    }

    @NonNull
    @Override
    public List<CameraLens> getLenses() {
        try {
            return lenses(mCameraManager, getActiveCamera());
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its lenses", e);
            return Collections.emptyList();
        }
    }

    @Override
    public void setLens(@Nullable CameraLens lens) {
        CameraLens before = activeLens();
        super.setLens(lens);
        CameraLens after = activeLens();
        if (before == null ? after == null : before.equals(after)) {
            return;
        }
        // Every stream changes lens, which takes a new session; it applies the zoom anew.
        restartActiveSession();
    }

    /**
     * The physical lenses behind a camera, widest first, or none where there is no choice: a
     * camera with one lens, or one before API 28, which cannot stream from a lens of its own.
     * Only lenses that can stream as the camera does count.
     *
     * <p>Public for the CameraX backend, which reaches the same characteristics through the camera
     * id underneath it.</p>
     */
    @NonNull
    public static List<CameraLens> lenses(@NonNull CameraManager cameraManager,
            @NonNull String cameraId) throws CameraAccessException {
        return lenses(cameraId, cameraManager::getCameraCharacteristics);
    }

    /** Where {@link #lenses(String, CharacteristicsSource)} reads characteristics from. */
    public interface CharacteristicsSource {
        /** A camera's characteristics, or null where they can't be read now. */
        @Nullable
        CameraCharacteristics get(@NonNull String cameraId) throws CameraAccessException;
    }

    /**
     * The lenses behind a camera as {@link #lenses(CameraManager, String)} finds them, with the
     * characteristics read from the given source, such as the CameraX backend's cache.
     */
    @NonNull
    public static List<CameraLens> lenses(@NonNull String cameraId,
            @NonNull CharacteristicsSource source) throws CameraAccessException {
        if (Build.VERSION.SDK_INT < 28) {
            return Collections.emptyList();
        }
        CameraCharacteristics characteristics = source.get(cameraId);
        if (characteristics == null) {
            return Collections.emptyList();
        }
        float focalLength = defaultFocalLength(characteristics);
        float sensorWidth = sensorWidth(characteristics);
        List<CameraLens> lenses = new ArrayList<>();
        for (String physicalId : physicalCameraIds(characteristics)) {
            CameraCharacteristics lens;
            try {
                lens = source.get(physicalId);
            } catch (CameraAccessException | IllegalArgumentException e) {
                Log.w(TAG, "Unable to inspect physical camera " + physicalId, e);
                continue;
            }
            if (lens == null) {
                continue;
            }
            if (!contains(lens.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) {
                // A depth or monochrome camera behind the logical one, not a lens to frame with.
                continue;
            }
            float lensFocalLength = defaultFocalLength(lens);
            float ratio = ZoomMath.lensStop(
                    lensFocalLength, sensorWidth(lens), focalLength, sensorWidth);
            if (ratio <= 0f) {
                continue;
            }
            SizeF sensor = lens.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            float diagonal = sensor == null ? 0f : (float) Math.hypot(
                    sensor.getWidth(), sensor.getHeight());
            lenses.add(CameraLens.of(cameraId, physicalId, ratio, lensFocalLength, diagonal));
        }
        if (lenses.size() < 2) {
            return Collections.emptyList();
        }
        Collections.sort(lenses, (a, b) -> Float.compare(a.getZoomRatio(), b.getZoomRatio()));
        return Collections.unmodifiableList(lenses);
    }

    /**
     * The physical cameras behind a logical one, which is how a phone with several lenses on one
     * side publishes them.
     */
    @NonNull
    private static Set<String> physicalCameraIds(@NonNull CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT < 28) {
            return Collections.emptySet();
        }
        int[] capabilities =
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (capabilities == null) {
            return Collections.emptySet();
        }
        for (int capability : capabilities) {
            if (capability
                    == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) {
                return characteristics.getPhysicalCameraIds();
            }
        }
        return Collections.emptySet();
    }

    /**
     * Whether the active camera may be streaming from its ultra-wide lens: a physical camera that
     * sits below 1 on the logical camera's zoom scale. Anything that can't be told, which includes
     * a camera that hasn't said which lens it streams from, counts as may be, as CameraX counts
     * it, since the answer only decides whether a workaround applies.
     *
     * @param physicalCameraId the lens the preview last said it streamed from, or null
     */
    boolean mayBeOnUltraWide(@Nullable String physicalCameraId) {
        if (physicalCameraId == null) {
            return true;
        }
        try {
            CameraCharacteristics logical =
                    characteristicsOf(getActiveCamera());
            CameraCharacteristics physical =
                    characteristicsOf(physicalCameraId);
            float stop = ZoomMath.lensStop(defaultFocalLength(physical), sensorWidth(physical),
                    defaultFocalLength(logical), sensorWidth(logical));
            // A lens that publishes no optics sits at 0, which counts too.
            return stop < 1f;
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its lens " + physicalCameraId, e);
            return true;
        }
    }

    /** The lens a zoom ratio of 1 means, which is the first a camera lists. See fieldOfView. */
    private static float defaultFocalLength(@NonNull CameraCharacteristics characteristics) {
        float[] focalLengths =
                characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return focalLengths == null || focalLengths.length == 0 ? 0f : focalLengths[0];
    }

    /** The width of a camera's sensor in millimetres, or 0 when it does not say. */
    private static float sensorWidth(@NonNull CameraCharacteristics characteristics) {
        SizeF sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        return sensor == null ? 0f : sensor.getWidth();
    }

    /**
     * The width of a camera's sensor in pixels, at the highest resolution it can read out.
     *
     * <p>A sensor that bins its pixels for ordinary use publishes the binned size as its pixel
     * array, and from API 31 the full size separately.</p>
     */
    private static int largestSensorWidth(@NonNull CameraCharacteristics characteristics) {
        Size pixels = null;
        if (Build.VERSION.SDK_INT >= 31) {
            pixels = characteristics.get(
                    CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION);
        }
        if (pixels == null) {
            pixels = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        }
        return pixels == null ? 0 : pixels.getWidth();
    }

    /** The width of the largest JPEG a camera offers, or 0 when it offers none. */
    private static int largestPictureWidth(@NonNull CameraCharacteristics characteristics) {
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
        Size largest = sizes == null ? null : largestWithin(Arrays.asList(sizes), null);
        return largest == null ? 0 : largest.getWidth();
    }

    /**
     * The active camera's zoom range: held at the lens picked, or else the narrower one a photo
     * mode's session lists; 1 to 1 when it cannot zoom or cannot be read.
     */
    @NonNull
    private Range<Float> zoomRange() {
        CameraLens lens = activeLens();
        if (lens != null) {
            // Held at the lens picked, which the camera would otherwise leave as it zooms.
            return new Range<>(lens.getZoomRatio(), lens.getZoomRatio());
        }
        Session session = mActiveSession;
        Range<Float> sessionRange = session == null ? null : session.getZoomRatioRange();
        if (sessionRange != null) {
            return sessionRange;
        }
        try {
            return zoomRange(characteristicsOf(getActiveCamera()));
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its zoom range", e);
            return new Range<>(1f, 1f);
        }
    }

    /**
     * A camera's zoom range, whichever way it zooms.
     *
     * <p>The zoom ratio control where the camera has it, which spans every lens a logical camera
     * can switch between. Otherwise a crop of the active array, where the ratio is how much of the
     * array is cropped away, up to the camera's maximum digital zoom.</p>
     */
    @NonNull
    static Range<Float> zoomRange(@NonNull CameraCharacteristics characteristics) {
        Range<Float> ratioRange = zoomRatioRange(characteristics);
        if (ratioRange != null) {
            return ratioRange;
        }
        Rect activeArray =
                characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Float maxDigitalZoom =
                characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        if (activeArray == null || maxDigitalZoom == null || maxDigitalZoom <= 1f) {
            return new Range<>(1f, 1f);
        }
        return new Range<>(1f, maxDigitalZoom);
    }

    /** Pulls the zoom into the active camera's range, which a lens switch can move. */
    private void clampZoomToActiveCamera() {
        Range<Float> range = zoomRange();
        float clamped = ZoomMath.clamp(mZoomRatio, range.getLower(), range.getUpper());
        if (clamped != mZoomRatio) {
            mZoomRatio = clamped;
            onZoomChanged(clamped);
        }
    }

    /**
     * Writes the zoom into a session's requests, without issuing them.
     *
     * <p>Prefers the zoom ratio control, which lets the camera switch physical lenses as it crosses
     * from one to the next. A crop region could only ever zoom within one lens.</p>
     */
    private void applyZoom(@NonNull Session session) throws CameraAccessException {
        if (activeLens() != null) {
            // A stream drawn from one lens shows all of it, which the logical camera's zoom
            // controls would otherwise crop or switch away from.
            session.setZoomRatio(null);
            session.setCropRegion(null);
            return;
        }
        CameraCharacteristics characteristics =
                characteristicsOf(getActiveCamera());
        // The ratio means the same whether the camera zooms by ratio or by a centred crop, so
        // that is what a renderer projects with either way.
        mLensGeometry.setZoomRatio(mZoomRatio);
        if (zoomRatioRange(characteristics) != null) {
            session.setZoomRatio(mZoomRatio);
            session.setCropRegion(null);
            return;
        }
        Rect activeArray =
                characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        session.setZoomRatio(null);
        session.setCropRegion(
                activeArray == null ? null : calculateCropRegion(activeArray, mZoomRatio));
    }

    /**
     * The camera's usable zoom ratio range, or null when the control is unavailable or the camera
     * cannot report it.
     *
     * <p>CONTROL_ZOOM_RATIO_RANGE arrives in API 30. A lower bound below one means the logical
     * camera has a wider physical lens to switch to.</p>
     */
    @Nullable
    private static Range<Float> zoomRatioRange(@NonNull CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT < 30) {
            return null;
        }
        Range<Float> range;
        try {
            range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        } catch (AssertionError error) {
            // A few phones throw here instead of answering, and nothing that reads a
            // characteristic expects an Error. We catch it on every phone, as CameraX does, and
            // zoom by cropping instead; the quirk only says whether the phone is known to throw.
            if (Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(characteristics)) {
                if (DEBUG) Log.d(TAG, "This phone cannot report its zoom ratio range", error);
            } else {
                Log.w(TAG, "The camera failed to report its zoom ratio range", error);
            }
            return null;
        }
        if (range == null || range.getUpper() <= range.getLower()) {
            return null;
        }
        return range;
    }

    /** The centred crop of the active array that zooms it by a ratio. */
    static Rect calculateCropRegion(Rect activeArray, float zoomRatio) {
        float zoom = Math.max(1f, zoomRatio);
        int cropWidth = Math.max(1, (int) (activeArray.width() / zoom));
        int cropHeight = Math.max(1, (int) (activeArray.height() / zoom));
        int cropLeft = (activeArray.width() - cropWidth) / 2;
        int cropTop = (activeArray.height() - cropHeight) / 2;
        return new Rect(
                activeArray.left + cropLeft,
                activeArray.top + cropTop,
                activeArray.left + cropLeft + cropWidth,
                activeArray.top + cropTop + cropHeight);
    }

    @Override
    public boolean hasFlash() {
        try {
            CameraCharacteristics characteristics = characteristicsOf(getActiveCamera());
            Boolean hasFlash = (characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
            if (hasFlash == null) {
                return false;
            }
            return hasFlash;
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to query camera", e);
        }

        return false;
    }

    /**
     * Whether the camera can hand back a frame it already has for a picture, rather than
     * exposing a new one after the request arrives.
     */
    boolean isZeroShutterLagSupported() {
        if (Build.VERSION.SDK_INT < 26) {
            return false;
        }
        try {
            return characteristicsOf(getActiveCamera())
                    .getAvailableCaptureRequestKeys().contains(CaptureRequest.CONTROL_ENABLE_ZSL);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Failed to ask whether the camera has zero shutter lag", e);
            return false;
        }
    }

    @Override
    public void pause() {
        if (!hasLiveSession()) {
            if (DEBUG) Log.w(TAG, "Cannot pause. No capture session.");
            return;
        }

        if (!mIsPaused) {
            try {
                if (Build.VERSION.SDK_INT >= 31 && mActiveSession instanceof ExtensionSession) {
                    ((ExtensionSession) mActiveSession).stop();
                } else if (mCaptureSession != null) {
                    mCaptureSession.stopRepeating();
                }
            } catch (CameraAccessException | RuntimeException e) {
                Log.e(TAG, "Failed to pause the camera", e);
            }
            mIsPaused = true;
        } else {
            if (DEBUG) Log.w(TAG, "Cannot pause. Was never unpaused.");
        }
    }

    @Override
    public void resume() {
        try {
            if (!hasLiveSession()) {
                if (DEBUG) Log.w(TAG, "Cannot resume. No capture session.");
                return;
            }

            if (mIsPaused) {
                try {
                    if (Build.VERSION.SDK_INT >= 31
                            && mActiveSession instanceof ExtensionSession) {
                        ((ExtensionSession) mActiveSession).start(mCameraDevice);
                    } else {
                        mActiveSession.onAvailable(mCameraDevice, mCaptureSession);
                    }
                } catch (CameraAccessException | RuntimeException e) {
                    Log.e(TAG, "Failed to resume the camera", e);
                }
            } else {
                if (DEBUG) {
                    Log.w(TAG, "Cannot resume. Was never paused.");
                }
            }
        } finally {
            mIsPaused = false;
        }
    }

    @Override
    public boolean isPaused() {
        return mIsPaused;
    }

    @Override
    public void setQuality(CameraView.Quality quality) {
        if (quality == getQuality()) {
            // The session already has these dimensions; rebuilding it would only stall the
            // preview, as an app restoring its settings in onResume would every time.
            return;
        }
        super.setQuality(quality);

        // The dimensions belong to the session, so it is rebuilt with them - except while
        // recording, which a rebuild would end. The session after it is built with the new
        // quality.
        if (mActiveSession != null && !isRecordingSession() && rebuildsSessionForSettings()) {
            setSession(createIdleSession());
        }
    }

    /**
     * Whether a setting the session carries rebuilds the session around it. A module whose
     * session belongs to something else keeps the one it has.
     */
    @AnyThread
    boolean rebuildsSessionForSettings() {
        return true;
    }

    @Override
    public void setFlash(CameraView.Flash flash) {
        super.setFlash(flash);

        // The strategy is carried by the repeating request, so the preview has to be reissued for
        // auto-exposure to converge under the new mode before the next capture.
        reissueRepeatingRequest("the flash strategy");
    }

    /**
     * Lights the flash continuously, on every request the session makes.
     *
     * <p>Refused only while a camera without a flash is open. A request made before then is kept,
     * and lights the torch on whichever camera opens if it has one.</p>
     *
     * <p>Turns low-light boost off, as {@link ICameraModule#setTorchEnabled} does on every
     * backend: it is an auto-exposure mode of its own, and the torch needs plain ON.</p>
     */
    @AnyThread
    @Override
    public void setTorchEnabled(boolean enabled) {
        if (enabled && mCameraDevice != null && !hasFlash()) {
            Log.w(TAG, "Ignoring torch request because the active camera has no flash unit");
            return;
        }
        boolean changed = enabled != isTorchEnabled() || (enabled && isLowLightBoostEnabled());
        super.setTorchEnabled(enabled);
        if (changed) {
            reissueRepeatingRequest("the torch");
        }
    }

    /**
     * Brightens the preview and recordings in the dark, through the auto-exposure mode
     * CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY.
     *
     * <p>Refused only while a camera without the mode is open, as on CameraX, and turns the torch
     * off. The camera itself falls back to plain ON for a session it cannot boost, which the
     * platform documents as anything beyond a preview and one encoder.</p>
     */
    @AnyThread
    @Override
    public void setLowLightBoostEnabled(boolean enabled) {
        if (enabled && mCameraDevice != null && !isLowLightBoostSupported()) {
            Log.w(TAG, "Ignoring low-light boost because the active camera does not support it");
            return;
        }
        boolean changed = enabled != isLowLightBoostEnabled() || (enabled && isTorchEnabled());
        super.setLowLightBoostEnabled(enabled);
        if (changed) {
            reissueRepeatingRequest("low-light boost");
        }
    }

    @Override
    public boolean isLowLightBoostSupported() {
        return offersLowLightBoost(getCameraCharacteristics());
    }

    /** Whether a camera lists the low-light boost auto-exposure mode. */
    static boolean offersLowLightBoost(@Nullable CameraCharacteristics characteristics) {
        return Build.VERSION.SDK_INT >= 35 && characteristics != null && contains(
                characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES),
                CameraCharacteristics.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY);
    }

    /**
     * Sets the exposure compensation index, in the camera's own steps.
     *
     * <p>With no camera open there is no range to hold the index to, so it is kept as given and
     * clamped once a session is configured. An open camera that cannot compensate refuses it.</p>
     */
    @AnyThread
    @Override
    public void setExposureCompensation(int exposureCompensation) {
        if (mCameraDevice == null) {
            super.setExposureCompensation(exposureCompensation);
            return;
        }
        Range<Integer> range = exposureCompensationRange(getCameraCharacteristics());
        if (range == null) {
            Log.w(TAG, "Ignoring exposure request because the active camera does not support it");
            return;
        }
        int clamped = range.clamp(exposureCompensation);
        boolean changed = clamped != getExposureCompensation();
        super.setExposureCompensation(clamped);
        if (changed) {
            reissueRepeatingRequest("exposure compensation");
        }
    }

    @MainThread
    @Override
    protected void onWhiteBalanceChanged() {
        reissueRepeatingRequest("white balance");
    }

    @MainThread
    @NonNull
    @Override
    public Set<CameraView.WhiteBalance> getSupportedWhiteBalances() {
        CameraCharacteristics characteristics = openCharacteristics();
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

    /** The colour temperatures the open camera balances for, or null where it can't. */
    @Nullable
    private Range<Integer> colorTemperatureRange() {
        CameraCharacteristics characteristics = openCharacteristics();
        return characteristics == null ? null
                : WhiteBalanceRequest.colorTemperatureRange(characteristics);
    }

    @MainThread
    @Override
    protected void onFocusDistanceChanged() {
        reissueRepeatingRequest("focus distance");
    }

    /**
     * Whether the open camera can be told a focus distance: it can turn autofocus off, and its
     * lens moves.
     */
    @MainThread
    @Override
    public boolean isManualFocusSupported() {
        CameraCharacteristics characteristics = openCharacteristics();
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
        CameraCharacteristics characteristics = openCharacteristics();
        return characteristics == null ? 0f : minimumFocusDistance(characteristics);
    }

    @MainThread
    @Override
    public boolean isFocusDistanceCalibrated() {
        CameraCharacteristics characteristics = openCharacteristics();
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

    /** The open camera's characteristics, or null with none open. */
    @Nullable
    private CameraCharacteristics openCharacteristics() {
        return mCameraDevice == null ? null : getCameraCharacteristics();
    }

    /**
     * Whether the camera can hold its exposure: what the session asks of it, which is everything
     * a camera does not publish that it cannot lock.
     */
    @MainThread
    @Override
    public boolean canLockExposure() {
        if (mCameraDevice == null) {
            return false;
        }
        return Build.VERSION.SDK_INT < 23 || !Boolean.FALSE.equals(getCameraCharacteristics()
                .get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE));
    }

    /**
     * Holds or frees focus on the running session, and rebuilds the repeating request with
     * auto-exposure and white balance held or freed.
     */
    @MainThread
    @Override
    protected void onLocksChanged() {
        if (mCameraDevice == null) {
            return;
        }
        boolean focus = holdsFocus();
        if (focus != mFocusTriggered) {
            triggerFocus(focus);
        }
        reissueRepeatingRequest("the locks");
    }

    /** What a camera that publishes no lock is asked for anyway, as for exposure. */
    @MainThread
    @Override
    public boolean canLockWhiteBalance() {
        if (mCameraDevice == null) {
            return false;
        }
        return Build.VERSION.SDK_INT < 23 || !Boolean.FALSE.equals(getCameraCharacteristics()
                .get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE));
    }

    /** Every metering but the whole frame needs a camera that takes exposure regions. */
    @MainThread
    @NonNull
    @Override
    public Set<CameraView.Metering> getSupportedMetering() {
        if (mCameraDevice == null || maxExposureRegions() <= 0) {
            return super.getSupportedMetering();
        }
        return Collections.unmodifiableSet(EnumSet.allOf(CameraView.Metering.class));
    }

    @MainThread
    @Override
    protected void onMeteringChanged() {
        if (mCameraDevice != null) {
            reissueRepeatingRequest("the metering");
        }
    }

    /** How many exposure regions the active camera takes, or 0 for none or no camera. */
    private int maxExposureRegions() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        Integer regions = characteristics == null ? null
                : characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        return regions == null ? 0 : regions;
    }

    /**
     * The regions auto-exposure meters, in the active array, or null to leave it to the camera.
     * With the whole frame metered, that is the point last focused on, if any, as it always was.
     *
     * @param focused the session's region for the point last focused on, or null
     */
    @Nullable
    MeteringRectangle[] meteringRegions(@Nullable MeteringRectangle focused) {
        CameraView.Metering metering = getMetering();
        if (metering == CameraView.Metering.MATRIX) {
            return focused == null ? null : new MeteringRectangle[] {focused};
        }
        // Placed on the region the preview shows, as a tap's focus and metering are.
        Rect region = previewedRegion();
        List<MeteringAreas.Area> areas = MeteringAreas.forMetering(metering, mFocusedArea,
                maxExposureRegions());
        if (region == null || areas.isEmpty()) {
            return focused == null ? null : new MeteringRectangle[] {focused};
        }
        MeteringRectangle[] regions = new MeteringRectangle[areas.size()];
        for (int i = 0; i < areas.size(); i++) {
            Rect rect = new Rect(areas.get(i).rect);
            resize(rect, region);
            regions[i] = new MeteringRectangle(rect, areas.get(i).weight);
        }
        return regions;
    }

    /**
     * Begins a newly opened camera's wait for auto-exposure and white balance to settle. A camera
     * that never says they have is taken to have settled after a moment.
     */
    @MainThread
    private void startSettling() {
        mAutoExposureSettled = false;
        mAutoWhiteBalanceSettled = false;
        mFocusTriggered = false;
        mHandler.removeCallbacks(mSettleTimeout);
        mHandler.postDelayed(mSettleTimeout, SETTLE_TIMEOUT_MILLIS);
    }

    /**
     * Whether the repeating request needs results for a hold that waits on the session's controls
     * to settle. With nothing held, the preview asks for no results, as before there were holds.
     */
    boolean wantsSettleResults() {
        return (holdsAutoExposure() && !mAutoExposureSettled)
                || (holdsAutoWhiteBalance() && !mAutoWhiteBalanceSettled)
                || (holdsFocus() && !mFocusTriggered);
    }

    /** Whether auto-exposure is held, and has settled enough in this session to be. */
    boolean holdsSettledAutoExposure() {
        return holdsAutoExposure() && mAutoExposureSettled;
    }

    /** Whether auto white balance is held, and has settled enough in this session to be. */
    boolean holdsSettledAutoWhiteBalance() {
        return holdsAutoWhiteBalance() && mAutoWhiteBalanceSettled;
    }

    /** Reads whether a frame's auto-exposure and white balance have settled. */
    @MainThread
    void onSettleCaptured(@NonNull CaptureResult result) {
        onSettled(exposureSettled(result.get(CaptureResult.CONTROL_AE_STATE)),
                whiteBalanceSettled(result.get(CaptureResult.CONTROL_AWB_STATE)));
    }

    /**
     * Whether a reported auto-exposure state has settled: converged, locked, or converged too dark
     * for anything but the flash, or not reported at all by a camera that never will.
     */
    @VisibleForTesting
    static boolean exposureSettled(@Nullable Integer state) {
        return state == null
                || state == CaptureResult.CONTROL_AE_STATE_CONVERGED
                || state == CaptureResult.CONTROL_AE_STATE_LOCKED
                || state == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED;
    }

    /** Whether a reported auto white balance state has settled, as for exposure. */
    @VisibleForTesting
    static boolean whiteBalanceSettled(@Nullable Integer state) {
        return state == null
                || state == CaptureResult.CONTROL_AWB_STATE_CONVERGED
                || state == CaptureResult.CONTROL_AWB_STATE_LOCKED;
    }

    /**
     * Marks what has settled, and applies a hold that was waiting for it. Focus is held from the
     * first frame, since the camera finishes the scan it is in before it holds.
     */
    @MainThread
    private void onSettled(boolean exposure, boolean whiteBalance) {
        boolean reissue = (exposure && !mAutoExposureSettled && holdsAutoExposure())
                || (whiteBalance && !mAutoWhiteBalanceSettled && holdsAutoWhiteBalance());
        mAutoExposureSettled |= exposure;
        mAutoWhiteBalanceSettled |= whiteBalance;
        if (mAutoExposureSettled && mAutoWhiteBalanceSettled) {
            mHandler.removeCallbacks(mSettleTimeout);
        }
        if (holdsFocus() && !mFocusTriggered) {
            triggerFocus(true);
        }
        if (reissue) {
            reissueRepeatingRequest("the held exposure");
        }
    }

    /**
     * Asks the running session to hold its focus where it is, or to focus continuously again.
     * In continuous focus, the camera finishes the scan it is in and then holds until told
     * otherwise.
     */
    @MainThread
    private void triggerFocus(boolean hold) {
        if (mCameraDevice == null || mCaptureSession == null || mIsPaused
                || !(mActiveSession instanceof SessionImpl)) {
            return;
        }
        if (!focusesAutomatically()) {
            mFocusTriggered = hold;
            return;
        }
        try {
            CaptureRequest.Builder builder =
                    ((SessionImpl) mActiveSession).newRepeatingRequestBuilder(mCameraDevice);
            if (builder == null) {
                return;
            }
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, hold
                    ? CaptureRequest.CONTROL_AF_TRIGGER_START
                    : CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            mCaptureSession.capture(builder.build(), null, mHandler);
            mFocusTriggered = hold;
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "The camera would not " + (hold ? "hold" : "free") + " its focus", e);
        }
    }

    /** Whether the active camera focuses by itself, so that it has a focus to hold. */
    private boolean focusesAutomatically() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        int[] modes = characteristics == null ? null
                : characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (modes == null) {
            return false;
        }
        for (int mode : modes) {
            if (mode != CaptureRequest.CONTROL_AF_MODE_OFF) {
                return true;
            }
        }
        return false;
    }

    /** 0 for a camera that cannot compensate, whatever range it publishes. */
    @Override
    public int getMinExposureCompensation() {
        Range<Integer> range = exposureCompensationRange(getCameraCharacteristics());
        return range == null ? 0 : range.getLower();
    }

    /** 0 for a camera that cannot compensate, whatever range it publishes. */
    @Override
    public int getMaxExposureCompensation() {
        Range<Integer> range = exposureCompensationRange(getCameraCharacteristics());
        return range == null ? 0 : range.getUpper();
    }

    /** CONTROL_AE_COMPENSATION_STEP, or 0 for a camera that cannot compensate. */
    @Override
    public float getExposureCompensationStep() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        if (exposureCompensationRange(characteristics) == null) {
            return 0f;
        }
        Rational step = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        return step == null ? 0f : step.floatValue();
    }

    @Override
    public boolean isExposureCompensationSupported() {
        return exposureCompensationRange(getCameraCharacteristics()) != null;
    }

    /**
     * The exposure index every request carries, and so every picture's Exif: the one asked for,
     * held to the active camera's range, or null for a camera that cannot compensate.
     */
    @Nullable
    Integer getRequestedExposureCompensation() {
        Range<Integer> range = exposureCompensationRange(getCameraCharacteristics());
        return range == null ? null : range.clamp(getExposureCompensation());
    }

    /** MANUAL_SENSOR is what takes an ISO, an exposure time and a frame duration of the app's. */
    @MainThread
    @Override
    public boolean isManualExposureSupported() {
        if (mCameraDevice == null) {
            return false;
        }
        CameraCharacteristics characteristics = getCameraCharacteristics();
        int[] capabilities = characteristics == null ? null
                : characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (capabilities != null) {
            for (int capability : capabilities) {
                if (capability
                        == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) {
                    return true;
                }
            }
        }
        return false;
    }

    @MainThread
    @Override
    public int getMinIso() {
        Range<Integer> range = isoRange();
        return range == null ? 0 : range.getLower();
    }

    @MainThread
    @Override
    public int getMaxIso() {
        Range<Integer> range = isoRange();
        return range == null ? 0 : range.getUpper();
    }

    @MainThread
    @Override
    public long getMinExposureTimeNanos() {
        Range<Long> range = exposureTimeRange();
        return range == null ? 0 : range.getLower();
    }

    @MainThread
    @Override
    public long getMaxExposureTimeNanos() {
        Range<Long> range = exposureTimeRange();
        return range == null ? 0 : range.getUpper();
    }

    /** The ISOs the active camera takes, or null where it takes none of the app's. */
    @Nullable
    private Range<Integer> isoRange() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        return characteristics == null || !isManualExposureSupported() ? null
                : characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
    }

    /** The exposure times the active camera takes, or null where it takes none of the app's. */
    @Nullable
    private Range<Long> exposureTimeRange() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        return characteristics == null || !isManualExposureSupported() ? null
                : characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
    }

    @MainThread
    @Override
    protected void onManualExposureChanged() {
        if (mCameraDevice != null) {
            reissueRepeatingRequest("the manual exposure");
        }
    }

    /**
     * The ISO and exposure time to ask for, or null to leave exposure to the camera.
     *
     * @param maxFrameNanos the longest a frame of the request may be exposed, or 0 for a
     *     picture, which takes as long as the app asked
     */
    @Nullable
    ManualExposure manualExposure(long maxFrameNanos) {
        Range<Integer> isos = isoRange();
        Range<Long> times = exposureTimeRange();
        if (!isExposureManual() || isos == null || times == null) {
            return null;
        }
        Integer index = getRequestedExposureCompensation();
        float compensation = index == null ? 0f : index * getExposureCompensationStep();
        ManualExposure exposure = ManualExposure.of(getIso(), getExposureTimeNanos(),
                mMeteredIso, mMeteredTimeNanos, compensation, isos.getLower(), isos.getUpper(),
                times.getLower(), times.getUpper());
        return exposure == null || maxFrameNanos <= 0 ? exposure
                : exposure.withinFrame(maxFrameNanos, isos.getUpper());
    }

    @Override
    public int getMeteredIso() {
        return mMeteredIso;
    }

    @Override
    public long getMeteredExposureTimeNanos() {
        return mMeteredTimeNanos;
    }

    /**
     * Reads a frame's result: what the camera's own metering chose, while it chooses, for working
     * out an exposure with one half fixed, and the readings for the view.
     */
    @MainThread
    void onFrameResult(@NonNull CaptureResult result) {
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        Long time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        if (!isExposureManual() && iso != null && time != null) {
            mMeteredIso = iso;
            mMeteredTimeNanos = time;
        }
        if (!wantsReadings()) {
            return;
        }
        Float focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
        Integer temperature = Build.VERSION.SDK_INT >= 36
                ? result.get(CaptureResult.COLOR_CORRECTION_COLOR_TEMPERATURE) : null;
        onCaptureReadings(iso == null ? 0 : iso, time == null ? 0 : time,
                focus == null ? Float.NaN : focus, temperature == null ? 0 : temperature);
    }

    @MainThread
    @Override
    public void onReadingsWanted() {
        reissueRepeatingRequest("readings");
    }

    /** Whether the repeating request needs each frame's result for metering or readings. */
    boolean wantsFrameResults() {
        return wantsReadings() || (mCameraDevice != null && isManualExposureSupported());
    }

    /** Holds the index to the range of the camera now configured, for one set before it was. */
    private void clampExposureCompensation() {
        Range<Integer> range = exposureCompensationRange(getCameraCharacteristics());
        if (range != null) {
            super.setExposureCompensation(range.clamp(getExposureCompensation()));
        }
    }

    /**
     * The exposure compensation range a camera can apply, or null for one that cannot.
     *
     * <p>A range that stops at zero on either side counts as none, which is where every backend
     * draws the line. The platform publishes 0 to 0 for a camera without compensation, and a
     * range that can only go one way is a camera that does not keep to that.</p>
     */
    @Nullable
    static Range<Integer> exposureCompensationRange(
            @Nullable CameraCharacteristics characteristics) {
        Range<Integer> range = characteristics == null ? null
                : characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if (range == null || range.getLower() == 0 || range.getUpper() == 0) {
            return null;
        }
        return range;
    }

    /**
     * Steadies the preview and a recording, each as far as the camera can.
     *
     * <p>Refused only while a camera that can steady neither is open. The mode is a session
     * parameter on many cameras, so a change rebuilds the session rather than reissuing a request,
     * except while recording: a recording keeps the mode it started with, and the session after it
     * is built with the new one.</p>
     */
    @AnyThread
    @Override
    public void setStabilizationEnabled(boolean enabled) {
        if (enabled && mCameraDevice != null && !isStabilizationSupported()) {
            Log.w(TAG, "Ignoring stabilization because the active camera does not support it");
            return;
        }
        // Dropping a mode picked changes the requests too, even with the switch unchanged.
        boolean changed = enabled != isStabilizationEnabled()
                || getPickedStabilizationMode() != null;
        super.setStabilizationEnabled(enabled);
        if (changed) {
            restartActiveSession();
        }
    }

    /**
     * True when the camera can steady either the preview or a recording digitally.
     *
     * <p>Optical stabilization is used where a camera has it but does not count here, because the
     * CameraX backend does not count it either, and a camera with only OIS would otherwise be
     * supported on one backend and not the other.</p>
     */
    @Override
    public boolean isStabilizationSupported() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        return offersPreviewStabilization(characteristics)
                || offersVideoStabilization(characteristics);
    }

    @Override
    protected boolean hasActiveCamera() {
        return mCameraDevice != null;
    }

    /** The stabilization mode picked, or null for the best available. For the sessions. */
    @Nullable
    CameraView.StabilizationMode getStabilizationModePicked() {
        return getPickedStabilizationMode();
    }

    @Override
    public void setStabilizationMode(@NonNull CameraView.StabilizationMode mode) {
        // The pick, not the mode reported: OFF picked asks for more than the switch turned off.
        CameraView.StabilizationMode before = getPickedStabilizationMode();
        super.setStabilizationMode(mode);
        if (getPickedStabilizationMode() != before) {
            restartActiveSession();
        }
    }

    @NonNull
    @Override
    public Set<CameraView.StabilizationMode> getSupportedStabilizationModes() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        Set<CameraView.StabilizationMode> modes = EnumSet.of(CameraView.StabilizationMode.OFF);
        if (offersVideoStabilization(characteristics)) {
            modes.add(CameraView.StabilizationMode.STANDARD);
        }
        if (offersPreviewStabilization(characteristics)) {
            modes.add(CameraView.StabilizationMode.PREVIEW);
        }
        if (offersOpticalStabilization(characteristics)) {
            modes.add(CameraView.StabilizationMode.OPTICAL);
        }
        return modes;
    }

    /** What turning stabilization on applies first: see {@link SessionImpl#applyStabilization}. */
    @NonNull
    @Override
    protected CameraView.StabilizationMode bestStabilizationMode() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        if (offersPreviewStabilization(characteristics)) {
            return CameraView.StabilizationMode.PREVIEW;
        }
        if (offersVideoStabilization(characteristics)) {
            return CameraView.StabilizationMode.STANDARD;
        }
        if (offersOpticalStabilization(characteristics)) {
            return CameraView.StabilizationMode.OPTICAL;
        }
        return CameraView.StabilizationMode.OFF;
    }

    @Override
    public void setNoiseReduction(@NonNull CameraView.ProcessingLevel level) {
        CameraView.ProcessingLevel before = getNoiseReduction();
        super.setNoiseReduction(level);
        if (getNoiseReduction() != before) {
            restartActiveSession();
        }
    }

    @NonNull
    @Override
    public Set<CameraView.ProcessingLevel> getSupportedNoiseReductions() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        return processingLevels(characteristics == null ? null : characteristics.get(
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES));
    }

    @Override
    public void setSharpening(@NonNull CameraView.ProcessingLevel level) {
        CameraView.ProcessingLevel before = getSharpening();
        super.setSharpening(level);
        if (getSharpening() != before) {
            restartActiveSession();
        }
    }

    @NonNull
    @Override
    public Set<CameraView.ProcessingLevel> getSupportedSharpenings() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        return processingLevels(characteristics == null ? null : characteristics.get(
                CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES));
    }

    /**
     * The levels a camera's noise reduction or edge modes give: AUTO always, and each of OFF,
     * FAST and HIGH_QUALITY it lists. The two keys number those three alike.
     *
     * <p>Public for the CameraX backend, which reads the same keys through the camera under it.</p>
     */
    @NonNull
    public static Set<CameraView.ProcessingLevel> processingLevels(@Nullable int[] modes) {
        Set<CameraView.ProcessingLevel> levels = EnumSet.of(CameraView.ProcessingLevel.AUTO);
        if (contains(modes, CameraMetadata.NOISE_REDUCTION_MODE_OFF)) {
            levels.add(CameraView.ProcessingLevel.OFF);
        }
        if (contains(modes, CameraMetadata.NOISE_REDUCTION_MODE_FAST)) {
            levels.add(CameraView.ProcessingLevel.FAST);
        }
        if (contains(modes, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)) {
            levels.add(CameraView.ProcessingLevel.HIGH_QUALITY);
        }
        return levels;
    }

    /**
     * The noise reduction or edge mode a level asks a camera for, or null for AUTO, which leaves
     * the request's template to choose. The two keys number OFF, FAST and HIGH_QUALITY alike.
     */
    @Nullable
    public static Integer processingMode(@NonNull CameraView.ProcessingLevel level) {
        switch (level) {
            case OFF:
                return CameraMetadata.NOISE_REDUCTION_MODE_OFF;
            case FAST:
                return CameraMetadata.NOISE_REDUCTION_MODE_FAST;
            case HIGH_QUALITY:
                return CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY;
            default:
                return null;
        }
    }

    /** Whether a camera can steady the preview, and with it every other stream it outputs. */
    static boolean offersPreviewStabilization(@Nullable CameraCharacteristics characteristics) {
        return Build.VERSION.SDK_INT >= 33 && characteristics != null && contains(
                characteristics.get(
                        CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION);
    }

    /** Whether a camera can steady what it sends to an encoder. */
    static boolean offersVideoStabilization(@Nullable CameraCharacteristics characteristics) {
        return characteristics != null && contains(
                characteristics.get(
                        CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON);
    }

    /**
     * Whether a camera can say, with each frame, how far its optical stabilisation moved the
     * picture.
     */
    @RequiresApi(28)
    static boolean offersOisData(@Nullable CameraCharacteristics characteristics) {
        return characteristics != null && contains(
                characteristics.get(
                        CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES),
                CameraCharacteristics.STATISTICS_OIS_DATA_MODE_ON);
    }

    /**
     * The frame rates a camera records slow motion at through this backend, slowest first, read
     * from its characteristics alone: none for a front camera, as
     * {@link #getSupportedSlowMotionFrameRates} lists none. Public for the CameraX backend, which
     * hands such recordings to this one.
     */
    @NonNull
    public static List<Integer> slowMotionFrameRates(
            @Nullable CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT < 23 || characteristics == null
                || Objects.equals(characteristics.get(CameraCharacteristics.LENS_FACING),
                        CameraCharacteristics.LENS_FACING_FRONT)
                || !contains(characteristics.get(
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)) {
            return Collections.emptyList();
        }
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? Collections.emptyList()
                : SlowMotion.frameRates(Arrays.asList(map.getHighSpeedVideoFpsRanges()));
    }

    /**
     * Whether this backend records log from a camera, as far as its characteristics and the
     * device's GL and encoders say, before any renderer of the app's. Public for the CameraX
     * backend, which hands such recordings to this one.
     */
    public static boolean recordsLog(@Nullable CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT < 34 || characteristics == null
                || !HdrEglSurface.isSupported(HdrEglSurface.HLG)
                || hdrProfile(characteristics) != DynamicRangeProfiles.HLG10) {
            return false;
        }
        DynamicRangeProfiles profiles = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
        return profiles != null && streamsBeside(
                profiles.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10))
                && main10Level() > 0;
    }

    /** Whether a camera has a lens it can steady optically. Public for the CameraX backend. */
    public static boolean offersOpticalStabilization(
            @Nullable CameraCharacteristics characteristics) {
        return characteristics != null && contains(
                characteristics.get(
                        CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON);
    }

    /**
     * Whether a camera lists a mode.
     *
     * <p>The lists are searched rather than read as enumerations, because they need not hold only
     * values the platform defines: Samsung's front cameras list auto-exposure modes 101, 102 and
     * 104 beside the standard ones.</p>
     */
    static boolean contains(@Nullable int[] modes, int mode) {
        if (modes == null) {
            return false;
        }
        for (int candidate : modes) {
            if (candidate == mode) {
                return true;
            }
        }
        return false;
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
     * The angle of view, worked out from the lens's calibration, or else from the sensor's size
     * and the lens in front of it.
     *
     * <p>Zoom is applied on top, since the request this session is issuing is what decides how
     * much of that view is actually being shown.</p>
     */
    private float fieldOfView(boolean horizontal) {
        try {
            CameraCharacteristics characteristics =
                    characteristicsOf(getActiveCamera());
            float[] focalLengths =
                    characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            // The first focal length, not the shortest: a zoom ratio of one means the lens the
            // camera uses by default, and that is the one this array leads with. On a logical
            // camera the shortest belongs to the ultra-wide, which the ratio reaches by going
            // below one - so taking it here and then applying the ratio would count it twice.
            float focalLength = focalLengths == null || focalLengths.length == 0
                    ? 0f : focalLengths[0];
            float full = TransformMath.fieldOfViewDegrees(horizontal,
                    Build.VERSION.SDK_INT >= 23 ? characteristics.get(
                            CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) : null,
                    characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                    characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE),
                    characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
                    focalLength);
            // The ratio means the same thing whether the camera zooms by ratio or by crop, so the
            // one every request carries is the one the picture was taken at.
            return TransformMath.zoomedFieldOfViewDegrees(full, mZoomRatio);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
            if (DEBUG) Log.d(TAG, "Could not work out the field of view", error);
            return 0f;
        }
    }

    /**
     * The Exif a picture taken now should carry about how it was taken: the active camera's
     * optics, and the zoom, exposure compensation and flash this session requests.
     */
    @NonNull
    ExifCaptureParameters exifCaptureParameters() {
        ExifCaptureParameters parameters;
        try {
            parameters = ExifCaptureParameters.forCamera(mCameraManager, getActiveCamera())
                    .setZoomRatio(mZoomRatio);
        } catch (CameraAccessException | RuntimeException error) {
            Log.w(TAG, "Unable to describe the camera for a picture's Exif", error);
            parameters = new ExifCaptureParameters();
        }
        Integer exposureCompensation = getRequestedExposureCompensation();
        return parameters
                .setExposureCompensation(exposureCompensation == null ? 0 : exposureCompensation)
                .setFlash(getEffectiveFlash(), hasFlash())
                .setPhotoMode(getPhotoModeInUse());
    }

    /** Rebuilds the repeating request, for a setting the request itself carries. */
    private void reissueRepeatingRequest(String what) {
        mHandler.post(() -> {
            if (!hasLiveSession() || mIsPaused) {
                return;
            }
            try {
                invalidateActiveSession();
            } catch (CameraAccessException | RuntimeException e) {
                Log.e(TAG, "Failed to apply " + what, e);
            }
        });
    }

    /**
     * Whether a session is configured and running: an ordinary one in its capture session, or
     * one through the camera's own photo mode.
     */
    private boolean hasLiveSession() {
        if (mCameraDevice == null || mActiveSession == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 31 && mActiveSession instanceof ExtensionSession) {
            return ((ExtensionSession) mActiveSession).isConfigured();
        }
        return mCaptureSession != null;
    }

    /** Sends the active session's repeating request again, with whatever has changed since. */
    private void invalidateActiveSession() throws CameraAccessException {
        if (Build.VERSION.SDK_INT >= 31 && mActiveSession instanceof ExtensionSession) {
            ((ExtensionSession) mActiveSession).start(mCameraDevice);
        } else {
            mActiveSession.onInvalidate(mCameraDevice, mCaptureSession);
        }
    }

    @Override
    public boolean isCameraReady() {
        return hasLiveSession();
    }

    @Override
    public boolean isColorSpaceSupported(CameraView.ColorSpace colorSpace) {
        if (colorSpace == CameraView.ColorSpace.SRGB) {
            return true;
        }
        if (Build.VERSION.SDK_INT < 34) {
            // The session could not be told about a colour space before API 34, so asking for one
            // would silently produce sRGB anyway.
            return false;
        }
        try {
            return listsColorSpace(characteristicsOf(getActiveCamera())
                            .get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES),
                    colorSpace, ImageFormat.JPEG);
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its colour space profiles", error);
            return false;
        }
    }

    @Override
    public void setColorSpace(CameraView.ColorSpace colorSpace) {
        CameraView.ColorSpace before = getColorSpace();
        super.setColorSpace(colorSpace);
        if (getColorSpace() != before) {
            // The colour space belongs to the session, not to a request, so it only takes hold
            // when the session is built again.
            restartActiveSession();
        }
    }

    /**
     * Whether a camera's colour space profiles list a colour space for an image format.
     *
     * <p>Public for the CameraX backend, which reads the same profiles through the camera
     * underneath it, so that both backends agree on what a camera can record.</p>
     *
     * @param profiles the camera's REQUEST_AVAILABLE_COLOR_SPACE_PROFILES, or null for a camera
     *     that reports none
     */
    @RequiresApi(34)
    public static boolean listsColorSpace(@Nullable ColorSpaceProfiles profiles,
            @NonNull CameraView.ColorSpace colorSpace, int format) {
        ColorSpace.Named named = namedColorSpace(colorSpace);
        return named != null && profiles != null
                && profiles.getSupportedColorSpaces(format).contains(named);
    }

    /**
     * The platform's name for a colour space, or null for one it does not have.
     *
     * <p>Only callable once the platform is known to be new enough: the return type itself only
     * exists from API 26, so a caller that has not checked risks failing to load rather than
     * getting a null. Public for the CameraX backend, which names the same colour space to its
     * session.</p>
     */
    @RequiresApi(34)
    @Nullable
    public static ColorSpace.Named namedColorSpace(CameraView.ColorSpace colorSpace) {
        switch (colorSpace) {
            case DISPLAY_P3:
                return ColorSpace.Named.DISPLAY_P3;
            case SRGB:
                return ColorSpace.Named.SRGB;
            default:
                return null;
        }
    }

    @AnyThread
    @Override
    protected boolean writesPictureFormat(CameraView.PictureFormat format) {
        if (format == CameraView.PictureFormat.RAW
                || format == CameraView.PictureFormat.RAW_JPEG) {
            // A drawn picture is a JPEG, so there is no sensor frame to write a DNG from. A few
            // phones say they write RAW and get it wrong, or fail to write it beside a JPEG.
            CameraCharacteristics characteristics = getCameraCharacteristics();
            return !isDrawingFrames() && writesRaw(characteristics)
                    && !Camera2Quirks.RAW_IS_BROKEN.matches(characteristics)
                    && (format == CameraView.PictureFormat.RAW
                            || !Camera2Quirks.RAW_BESIDE_JPEG_FAILS.matches(characteristics));
        }
        if (format == CameraView.PictureFormat.HEIF) {
            // The camera's own, or else encoded from its JPEG.
            return (getColorSpace() == CameraView.ColorSpace.SRGB && !isDrawingFrames()
                    && !isBesideOtherCameras() && listsHeic(getCameraCharacteristics()))
                    || super.writesPictureFormat(format);
        }
        if (format != CameraView.PictureFormat.ULTRA_HDR) {
            return super.writesPictureFormat(format);
        }
        if (Build.VERSION.SDK_INT < 34 || isDrawingFrames()) {
            return false;
        }
        try {
            return writesUltraHdr(
                    characteristicsOf(getActiveCamera()), getColorSpace());
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report whether it writes Ultra HDR", error);
            return false;
        }
    }

    @Override
    public void setAspectRatio(@NonNull CameraView.AspectRatio aspectRatio) {
        CameraView.AspectRatio before = getAspectRatio();
        super.setAspectRatio(aspectRatio);
        if (aspectRatio != before) {
            // The outputs' sizes belong to the session, so a new one is built around the shape.
            mAwaitingStillSession = true;
            restartActiveSession();
        }
    }

    @Override
    public void setPictureFormat(CameraView.PictureFormat format) {
        CameraView.PictureFormat before = getPictureFormat();
        boolean ownHeicBefore = writesOwnHeic();
        super.setPictureFormat(format);
        // HEIF encoded from the camera's JPEG keeps the JPEG's reader; the camera's own HEIC
        // needs one of its own.
        if (capturedFormat(getPictureFormat()) != capturedFormat(before)
                || writesOwnHeic() != ownHeicBefore) {
            // The format belongs to the still's reader, which the session is built around. Until
            // the camera configures the new session, a capture in this format has nowhere to go.
            mAwaitingStillSession = true;
            restartActiveSession();
        }
    }

    /**
     * Whether pictures are the camera's own HEIC: HEIF is asked for, from API 29, on a camera
     * that lists HEIC outputs, with nothing drawing and no other camera beside it, whose shared
     * stream table promises JPEG only. Elsewhere HEIF is encoded from the camera's JPEG.
     */
    boolean writesOwnHeic() {
        return Build.VERSION.SDK_INT >= 29
                && getPictureFormat() == CameraView.PictureFormat.HEIF
                && getColorSpace() == CameraView.ColorSpace.SRGB
                && !isDrawingFrames() && !isBesideOtherCameras()
                && listsHeic(getCameraCharacteristics());
    }

    /** Whether a camera lists HEIC outputs, which it writes from API 29. */
    @VisibleForTesting
    static boolean listsHeic(@Nullable CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT < 29 || characteristics == null) {
            return false;
        }
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.HEIC);
        return sizes != null && sizes.length > 0;
    }

    /**
     * Whether a camera can be asked for a DNG.
     *
     * <p>It has to say so twice: the RAW capability, which promises the metadata needed to
     * interpret the sensor's readings, and a RAW_SENSOR output at a size DngCreator accepts. A
     * camera can publish either without the other.</p>
     */
    @VisibleForTesting
    static boolean writesRaw(@Nullable CameraCharacteristics characteristics) {
        if (characteristics == null) {
            return false;
        }
        int[] capabilities =
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (capabilities == null) {
            return false;
        }
        for (int capability : capabilities) {
            if (capability == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) {
                return DngWriter.sensorSize(characteristics) != null;
            }
        }
        return false;
    }

    /**
     * The sizes the active camera offers an output, with the ones this phone gets wrong left out
     * and the ones it leaves out put back; on every other phone, the sizes given.
     */
    @NonNull
    Size[] outputSizes(@NonNull Camera2Quirks.Output output, @Nullable Size[] sizes) {
        return Camera2Quirks.outputSizes(
                getCameraCharacteristics(), activeCameraOrDefault(), output, sizes);
    }

    /**
     * The sizes the active camera offers a recording, with the ones this phone gets wrong, or
     * records wrong, left out; on every other phone, the sizes given.
     */
    @NonNull
    Size[] recordingSizes(@Nullable Size[] sizes) {
        return Camera2Quirks.recordingSizes(
                getCameraCharacteristics(), activeCameraOrDefault(), sizes);
    }

    /**
     * The view's size as the camera's frames lie, width then height: turned a quarter where the
     * preview is turned a quarter onto the view, as a portrait view is on a landscape sensor. A
     * preview size is chosen to cover this, so the same view gets the same preview held either
     * way up.
     */
    @NonNull
    Size viewSizeInFrame() {
        int width = getWidth();
        int height = getHeight();
        int turn = TransformMath.within360(getSensorOrientation() - getDisplayRotation());
        return turn % 180 == 0 ? new Size(width, height) : new Size(height, width);
    }

    /**
     * The size an output takes on a phone whose outputs are cropped at any size but the one
     * CameraX tested; null on every other phone.
     */
    @Nullable
    Size verifiedSize(@NonNull Camera2Quirks.Output output) {
        return Camera2Quirks.verifiedSize(getCameraCharacteristics(), output);
    }

    /** The active camera's id, or the default camera's, which is 0, when it can't be read. */
    @NonNull
    private String activeCameraOrDefault() {
        try {
            return getActiveCamera();
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its id", error);
            return "0";
        }
    }

    /**
     * The active camera's characteristics, or null when they cannot be read.
     *
     * <p>DngCreator needs them whole rather than a key at a time, to describe the frame it
     * writes.</p>
     */
    @Nullable
    CameraCharacteristics getCameraCharacteristics() {
        try {
            return characteristicsOf(getActiveCamera());
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its characteristics", error);
            return null;
        }
    }

    /**
     * Holds a capture until the session being built for its format is configured.
     *
     * <p>One at a time: a second request replaces the first, failing it. The timeout is for a
     * session that never configures.</p>
     */
    private void awaitSessionThenCapture(@NonNull File file) {
        cancelPendingPicture(new CameraError.Cancelled("A newer picture took its place"));
        mPendingPictureFile = file;
        mPendingPictureTimeout = () -> {
            mPendingPictureTimeout = null;
            if (mPendingPictureFile != null) {
                Log.w(TAG, "The session this picture waits for never configured");
                mPendingPictureFile = null;
                onImageFailed(new CameraError.Unknown(
                        "The session this picture waits for never configured"));
            }
        };
        mHandler.postDelayed(mPendingPictureTimeout, PENDING_PICTURE_TIMEOUT_MILLIS);
    }

    /**
     * Whether a session is on its way and none is configured: the camera is configuring it, or it
     * waits for the one before it to close. Nothing can be captured until it is configured.
     */
    private boolean isSessionComing() {
        return mIsOpen && mCameraDevice != null && mCaptureSession == null
                && (mRegisteringSession != null || mNextSession != null);
    }

    /**
     * Whether the camera has closed and is opening again while it is still wanted, as a lens
     * switch leaves it. A picture asked for meanwhile waits for the session the camera opens
     * with, and a recording for the camera.
     */
    @MainThread
    private boolean isReopening() {
        return mIsOpen && mCameraDevice == null && mHasOpened;
    }

    /**
     * Starts the recording asked for while the camera reopened, if there was one, now that it is
     * open again.
     *
     * @return whether a recording started, which brings its own session
     */
    @MainThread
    private boolean takeHeldRecording() {
        Runnable held = mHeldRecording;
        if (held == null) {
            return false;
        }
        mHeldRecording = null;
        held.run();
        return mIsRecording;
    }

    /** Fails the recording asked for while the camera reopened, for a camera that won't now. */
    @MainThread
    private void failHeldRecording(@NonNull String reason) {
        if (mHeldRecording != null) {
            mHeldRecording = null;
            onVideoFailed(new CameraError.Cancelled(reason));
        }
    }

    /** Takes the picture that was waiting for this session, if there was one. */
    private void capturePendingPicture() {
        File file = mPendingPictureFile;
        if (file == null) {
            return;
        }
        mPendingPictureFile = null;
        if (mPendingPictureTimeout != null) {
            mHandler.removeCallbacks(mPendingPictureTimeout);
            mPendingPictureTimeout = null;
        }
        takePicture(file);
    }

    /** Drops a waiting capture, reporting the failure the caller is owed. */
    private void cancelPendingPicture(@NonNull CameraError error) {
        if (mPendingPictureTimeout != null) {
            mHandler.removeCallbacks(mPendingPictureTimeout);
            mPendingPictureTimeout = null;
        }
        if (mPendingPictureFile != null) {
            mPendingPictureFile = null;
            onImageFailed(error);
        }
    }

    /**
     * Holds a burst until the session being built for the format is configured, as
     * {@link #awaitSessionThenCapture} holds a picture. The timeout ends it for a session that
     * never configures.
     */
    private void awaitSessionThenBurst(@NonNull Burst burst) {
        mPendingBurst = burst;
        mPendingBurstTimeout = () -> {
            mPendingBurstTimeout = null;
            Burst pending = mPendingBurst;
            if (pending != null) {
                Log.w(TAG, "The session this picture waits for never configured");
                mPendingBurst = null;
                pending.end();
            }
        };
        mHandler.postDelayed(mPendingBurstTimeout, PENDING_PICTURE_TIMEOUT_MILLIS);
    }

    /** Starts the burst that was waiting for this session, if there was one. */
    private void startPendingBurst() {
        Burst burst = mPendingBurst;
        if (burst == null) {
            return;
        }
        mPendingBurst = null;
        if (mPendingBurstTimeout != null) {
            mHandler.removeCallbacks(mPendingBurstTimeout);
            mPendingBurstTimeout = null;
        }
        // Stopped while it waited, and already reported as having taken nothing.
        if (burst.isEnded()) {
            return;
        }
        startBurst(burst);
    }

    /** Ends a waiting burst, which then finishes with nothing taken. */
    private void cancelPendingBurst() {
        if (mPendingBurstTimeout != null) {
            mHandler.removeCallbacks(mPendingBurstTimeout);
            mPendingBurstTimeout = null;
        }
        Burst burst = mPendingBurst;
        if (burst != null) {
            mPendingBurst = null;
            burst.end();
        }
    }

    /**
     * Whether a camera writes JPEG_R, in the colour space asked for. The gain map is composed by
     * the camera, so one that does not list the format cannot produce it.
     */
    @RequiresApi(34)
    @VisibleForTesting
    static boolean writesUltraHdr(
            CameraCharacteristics characteristics, CameraView.ColorSpace colorSpace) {
        // A Pixel whose build doesn't report the fix gives its Ultra HDR an abnormal colour tone.
        if (Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(characteristics)) {
            return false;
        }
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.JPEG_R);
        if (sizes == null || sizes.length == 0) {
            return false;
        }
        if (colorSpace == CameraView.ColorSpace.SRGB) {
            return true;
        }
        return listsColorSpace(
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES),
                colorSpace, ImageFormat.JPEG_R);
    }

    /**
     * Rebuilds the session, for a setting the session itself carries, unless
     * {@link #isRecordingSession}. A session still on its way is rebuilt too: it was built from
     * the settings before.
     */
    private void restartActiveSession() {
        if (!rebuildsSessionForSettings()) {
            // No session comes, so nothing waits for one.
            mAwaitingStillSession = false;
            return;
        }
        mHandler.post(() -> {
            // One that follows a recording, say, built as the recording stopped, or one built for
            // the change before this one, while the session before it lets go.
            boolean sessionOnItsWay = mRegisteringSession != null || mNextSession != null;
            if (mCameraDevice == null || (mActiveSession == null && !sessionOnItsWay)
                    || mIsPaused || isRecordingSession()) {
                // No session is coming, or none until the recording ends, so a capture waiting for
                // one goes to the session there is.
                if (mRetirement == null) {
                    // Nor is a swap to stop the session drawing into an effect let go of, so the
                    // effect stops now.
                    stopLeavingEffects();
                }
                mAwaitingStillSession = false;
                capturePendingPicture();
                startPendingBurst();
                return;
            }
            setSession(createIdleSession());
        });
    }

    /**
     * Whether a recording owns the session, or is about to.
     *
     * <p>It cannot be rebuilt without ending the recording, so a setting the session carries waits
     * for the session built after it. That is the library's rule: a recording is never cut short
     * by a settings change. A stream is rebuilt like any other session, as CameraX rebinds one:
     * the session after asks the stream for its surface again, at whatever size it now needs.</p>
     */
    private boolean isRecordingSession() {
        return mIsRecording
                || mActiveSession instanceof VideoSession
                || mRegisteringSession instanceof VideoSession;
    }

    /**
     * The cameras that turned down a session feeding a motion photo's encoder, by id, so that
     * they are not asked again while this module lives.
     */
    private final Set<String> mMotionPhotoRefusals = new HashSet<>();

    /** Remembers that the active camera will not feed a motion photo. */
    private void refuseMotionPhotos() {
        try {
            mMotionPhotoRefusals.add(getActiveCamera());
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its id", error);
        }
    }

    /**
     * Whether this camera can take motion photos.
     *
     * <p>From LIMITED hardware upwards a camera promises a preview, an encoder and a still at once,
     * which is the combination a motion photo needs; LEGACY hardware promises nothing of the sort.
     * A front camera's clip is mirrored through GL, so it also needs GL to run here.</p>
     */
    @Override
    public boolean isMotionPhotoSupported() {
        if (!MotionPhotoRecorder.isSupported()) {
            return false;
        }
        if (isUsingFrontFacingCamera() && !isGlAvailable()) {
            return false;
        }
        try {
            String cameraId = getActiveCamera();
            if (mMotionPhotoRefusals.contains(cameraId)) {
                return false;
            }
            Integer level = characteristicsOf(cameraId)
                    .get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
            return level != null
                    && level != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its hardware level", error);
            return false;
        }
    }

    @Override
    protected void onMotionPhotoChanged() {
        restartActiveSession();
    }

    /** The encoder for the session being built to feed, or null for none. */
    @MainThread
    @Nullable
    MotionPhotoRecorder motionPhotoRecorder() {
        return getMotionPhotoRecorder();
    }

    /**
     * The largest still a session feeding a motion photo's encoder may ask for, or null for any.
     *
     * <p>FULL hardware promises a preview, a second preview-sized output and a still at the
     * sensor's maximum together. LIMITED hardware promises the still only at the recording size,
     * so there it is capped to the largest a recording could be.</p>
     */
    @Nullable
    Size motionPhotoPictureCap() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        Integer level = characteristics == null
                ? null : characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        if (level == null || level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL
                || level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3) {
            return null;
        }
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] recording = map == null ? null : map.getOutputSizes(MediaRecorder.class);
        return largestOf(recording);
    }

    /** The largest of a list of sizes by area, or null for none. */
    @VisibleForTesting
    @Nullable
    static Size largestOf(@Nullable Size[] sizes) {
        Size largest = null;
        if (sizes != null) {
            for (Size size : sizes) {
                if (largest == null || (long) size.getWidth() * size.getHeight()
                        > (long) largest.getWidth() * largest.getHeight()) {
                    largest = size;
                }
            }
        }
        return largest;
    }

    /**
     * Whether a picture can be taken while recording.
     *
     * <p>Camera2's mandatory stream combinations guarantee a preview, a recording and a still
     * together from LIMITED hardware upwards - that combination is what a camera app's
     * video-snapshot button uses - with the still no larger than the recording. LEGACY hardware
     * guarantees nothing of the sort, and a session it cannot configure costs the recording as
     * well as the picture, so there it records without one. So does a phone known to lose a
     * picture taken beside a recording.</p>
     */
    @Override
    public boolean isSnapshotWhileRecordingSupported() {
        // A slow-motion session has room for the preview and the recorder and nothing else.
        return getSlowMotionFrameRate() == 0 && isRecordingSnapshotSupported();
    }

    /**
     * The frame rates the active camera publishes for constrained high-speed recording.
     *
     * <p>None from a front camera. A high-speed session carries the preview and the recorder and
     * nothing between them, so a front recording could not be mirrored like its preview; and
     * CameraX, which takes no mirror mode in such a session, could not either.</p>
     */
    @NonNull
    @Override
    public List<Integer> getSupportedSlowMotionFrameRates() {
        StreamConfigurationMap map = highSpeedConfigurations();
        return map == null ? Collections.emptyList()
                : SlowMotion.frameRates(Arrays.asList(map.getHighSpeedVideoFpsRanges()));
    }

    /** The frame rates the active camera's auto-exposure can hold steady, slowest first. */
    @NonNull
    @Override
    public List<Integer> getSupportedVideoFrameRates() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        Range<Integer>[] ranges = characteristics == null ? null
                : characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) {
            return Collections.emptyList();
        }
        List<int[]> bounds = new ArrayList<>();
        for (Range<Integer> range : ranges) {
            bounds.add(new int[] {range.getLower(), range.getUpper()});
        }
        return VideoFormats.fixedFrameRates(bounds);
    }

    /**
     * The active camera's stream configurations, if it records slow motion here; null otherwise.
     *
     * <p>The capability is checked as well as the configurations, because it is the capability
     * that promises the session. The session itself arrived in API 23.</p>
     */
    @Nullable
    private StreamConfigurationMap highSpeedConfigurations() {
        if (Build.VERSION.SDK_INT < 23 || isUsingFrontFacingCamera()) {
            return null;
        }
        CameraCharacteristics characteristics = getCameraCharacteristics();
        if (characteristics == null || !contains(
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)) {
            return null;
        }
        return characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
    }

    /**
     * The size and frame rate range a slow-motion recording at this rate is made with, or null
     * where the active camera does not record at it.
     */
    @Nullable
    private VideoSession.HighSpeed highSpeedFor(int frameRate) {
        return highSpeedFor(frameRate, getQuality());
    }

    /**
     * The size the camera would write a recording's frames at, chosen as a recording chooses it:
     * the high-speed size in slow motion, otherwise the size for the quality, the shape asked for
     * and the preview beside it.
     */
    @Override
    @MainThread
    @Nullable
    public Size getVideoSize(@NonNull CameraView.Quality quality) {
        if (getSlowMotionFrameRate() > 0) {
            // A recording refuses slow motion it cannot make, so there is no size to give.
            if (Build.VERSION.SDK_INT < 23 || getEffect() != null || mBesideOthers) return null;
            VideoSession.HighSpeed chosen = highSpeedFor(getSlowMotionFrameRate(), quality);
            return chosen == null ? null : chosen.mSize;
        }
        CameraCharacteristics camera = getCameraCharacteristics();
        if (camera == null || !(mActiveSession instanceof PreviewSession)) return null;
        StreamConfigurationMap map =
                camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return null;
        return VideoSession.VideoSurface.cameraSizeFor(this,
                ((PreviewSession) mActiveSession).getPreviewSurface(), map, quality);
    }

    /** The high-speed size and range for a slow-motion rate at a quality, or null for none. */
    @Nullable
    private VideoSession.HighSpeed highSpeedFor(int frameRate,
            @NonNull CameraView.Quality quality) {
        StreamConfigurationMap map = highSpeedConfigurations();
        return map == null ? null : highSpeedFor(map, frameRate, quality, Build.VERSION.SDK_INT);
    }

    /**
     * The size and range a camera with these high-speed configurations records a slow-motion
     * rate with, or null where it records none at it.
     *
     * <p>The size is the one the rate's own range offers for the quality. Where the camera also
     * holds a whole multiple of the rate at that size, it runs at that instead and the recording
     * keeps one frame in so many (see {@link SlowMotion#fasterRangeFor}). That takes an encoder
     * told to drop frames, which an app can set up from API 29.</p>
     */
    @VisibleForTesting
    @Nullable
    static VideoSession.HighSpeed highSpeedFor(@NonNull StreamConfigurationMap map, int frameRate,
            @NonNull CameraView.Quality quality, int sdkInt) {
        try {
            List<Range<Integer>> ranges = Arrays.asList(map.getHighSpeedVideoFpsRanges());
            Range<Integer> range = SlowMotion.rangeFor(ranges, frameRate);
            if (range == null) {
                return null;
            }
            Size size = SlowMotion.sizeFor(
                    Arrays.asList(map.getHighSpeedVideoSizesFor(range)), quality);
            if (size == null) {
                return null;
            }
            Range<Integer> faster = null;
            if (sdkInt >= 29) {
                List<Range<Integer>> atSize = new ArrayList<>();
                for (Range<Integer> other : ranges) {
                    if (Arrays.asList(map.getHighSpeedVideoSizesFor(other)).contains(size)) {
                        atSize.add(other);
                    }
                }
                faster = SlowMotion.fasterRangeFor(atSize, frameRate);
            }
            return faster == null ? new VideoSession.HighSpeed(size, range)
                    : new VideoSession.HighSpeed(size, faster, frameRate);
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "The camera publishes no sizes for its own high-speed range", error);
            return null;
        }
    }

    /**
     * Whether a camera records a slow-motion rate at a quality by keeping one of its frames in so
     * many, from its characteristics alone. Public for the CameraX backend, whose own high-speed
     * recordings would come out jerking where this one runs the camera faster, so it hands them to
     * this one.
     */
    public static boolean slowMotionDropsFrames(@Nullable CameraCharacteristics characteristics,
            int frameRate, @NonNull CameraView.Quality quality) {
        if (characteristics == null
                || !slowMotionFrameRates(characteristics).contains(frameRate)) {
            return false;
        }
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        VideoSession.HighSpeed highSpeed = map == null ? null
                : highSpeedFor(map, frameRate, quality, Build.VERSION.SDK_INT);
        return highSpeed != null && highSpeed.dropsFrames();
    }

    boolean isRecordingSnapshotSupported() {
        try {
            CameraCharacteristics characteristics =
                    characteristicsOf(getActiveCamera());
            Integer level =
                    characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
            return level != null
                    && level != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                    && !Camera2Quirks.STILL_FAILS_BESIDE_RECORDING.matches(characteristics)
                    && !Camera2Quirks.STILL_FAILS_BESIDE_FRONT_RECORDING.matches(characteristics);
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its hardware level", error);
            return false;
        }
    }

    @Override
    public boolean isFaceDetectionSupported() {
        return faceDetectMode() != null;
    }

    @Override
    protected boolean setFaceDetectionEnabled(boolean enabled) {
        if (!enabled) {
            boolean wasEnabled = mFaceDetectMode != null;
            mFaceDetectMode = null;
            if (wasEnabled) {
                reissueRepeatingRequest("the end of face detection");
            }
            return true;
        }
        Integer mode = faceDetectMode();
        if (mode == null) {
            return false;
        }
        mFaceDetectMode = mode;
        reissueRepeatingRequest("face detection");
        return true;
    }

    /**
     * The face detection mode the repeating request should ask for, or null for none.
     *
     * <p>FULL adds eye and mouth positions and an identity that persists while a face is tracked;
     * SIMPLE gives only the bounds and a score. Both are computed by hardware that is already
     * finding faces to focus and expose for, so the richer mode is preferred where it exists.</p>
     */
    @Nullable
    private Integer faceDetectMode() {
        try {
            CameraCharacteristics characteristics =
                    characteristicsOf(getActiveCamera());
            int[] modes = characteristics.get(
                    CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES);
            Integer maxFaces =
                    characteristics.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT);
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
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its face detection modes", error);
            return null;
        }
    }

    /** The mode the repeating request is carrying, read by the sessions that build it. */
    @Nullable
    Integer getFaceDetectMode() {
        return mFaceDetectMode;
    }

    @Override
    public boolean isFocusSupported() {
        try {
            return supportsFocus(getActiveCamera());
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Unable to ask whether this camera can focus", e);
            return false;
        }
    }

    /**
     * Frames come from frame analysis, which every session here carries, and the subject needs a
     * region to focus or meter on.
     */
    @Override
    public boolean isSubjectTrackingSupported() {
        if (mCameraDevice == null || !isFrameAnalysisSupported()) {
            return false;
        }
        try {
            CameraCharacteristics characteristics =
                    characteristicsOf(getActiveCamera());
            Integer focusRegions =
                    characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            Integer exposureRegions =
                    characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            return (focusRegions != null && focusRegions > 0)
                    || (exposureRegions != null && exposureRegions > 0);
        } catch (CameraAccessException | RuntimeException e) {
            if (DEBUG) Log.d(TAG, "Unable to ask whether this camera can follow a subject", e);
            return false;
        }
    }

    /**
     * Moves the region continuous autofocus and auto-exposure work within, as a tap does, but
     * without waiting on the camera to converge or telling the view: the subject moves on before
     * it would.
     */
    @MainThread
    @Override
    protected void setSubjectArea(@Nullable Rect area) {
        if (mCaptureSession == null || mActiveSession == null || mCameraDevice == null) {
            return;
        }
        try {
            MeteringRectangle region = null;
            if (area != null) {
                Rect activeArray = characteristicsOf(getActiveCamera())
                        .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                if (activeArray == null) {
                    return;
                }
                Rect sensorArea = new Rect(area);
                resize(sensorArea, new Rect(0, 0, activeArray.width(), activeArray.height()));
                region = new MeteringRectangle(sensorArea, MeteringRectangle.METERING_WEIGHT_MAX);
            }
            mActiveSession.setMeteringRectangle(region);
            if (!mIsPaused) {
                mActiveSession.onInvalidate(mCameraDevice, mCaptureSession);
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Failed to move the subject's region", e);
        }
    }

    /** Whether a focus request is waiting on the camera to say what came of it. */
    boolean isFocusPending() {
        return mIsFocusPending;
    }

    /**
     * Reads the camera's focus state out of a capture result, and reports it once it settles.
     *
     * <p>The preview runs continuous autofocus, so what a tap does is move the region the camera
     * is already converging on. That shows up as the passive states rather than the locked ones a
     * triggered focus would produce, and both are the camera saying it has finished moving the
     * lens - so both answer the request, while the scanning states are it still working.</p>
     */
    void onFocusCaptured(@NonNull CaptureResult result) {
        if (!mIsFocusPending) {
            return;
        }
        Integer state = result.get(CaptureResult.CONTROL_AF_STATE);
        if (state == null) {
            // A camera that publishes no focus state will never answer, so there is nothing to
            // wait for; the view's timeout reports the request unresolved.
            return;
        }
        switch (state) {
            case CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED:
            case CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED:
                mIsFocusPending = false;
                onFocusCompleted(true);
                break;
            case CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED:
            case CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED:
                mIsFocusPending = false;
                onFocusCompleted(false);
                break;
            default:
                // Inactive or still scanning: the lens is in motion and the answer is not in yet.
                break;
        }
    }

    /**
     * Translates a capture result's faces and hands them to the view, on the main thread.
     *
     * <p>Called for every completed preview frame while face detection is on, so a camera that
     * sees nothing is not reported over and over: an empty result is passed on once, to clear
     * whatever was drawn, and then skipped until a face comes back.</p>
     */
    void onFacesCaptured(@NonNull CaptureResult result) {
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
        onFacesDetected(faces, faceToViewTransform());
    }

    /**
     * Maps face bounds onto the view.
     *
     * <p>Faces are reported in active-array coordinates, so the region the preview is actually
     * showing is the crop region when zoom is being done by cropping, and the whole array when the
     * camera is handling zoom itself through CONTROL_ZOOM_RATIO. Rotation is the sensor's own
     * orientation less the display's, which is what the preview transform applies.</p>
     */
    @NonNull
    private Matrix faceToViewTransform() {
        Rect region = previewedRegion();
        if (region == null) {
            return new Matrix();
        }
        return TransformMath.centerCrop(new RectF(region),
                TransformMath.within360(getSensorOrientation() - getDisplayRotation()),
                false /* the Camera2 preview is not mirrored */,
                getView().getWidth(), getView().getHeight());
    }

    /**
     * The region of the active array the preview shows: the crop region when zoom is being done
     * by cropping, and the whole array when the camera handles zoom itself through
     * CONTROL_ZOOM_RATIO. Null when the camera can't say.
     */
    @Nullable
    private Rect previewedRegion() {
        Rect region = mActiveSession == null ? null : mActiveSession.getCropRegion();
        return region != null ? region : activeArraySize();
    }

    /** The region the preview shows, which taps are placed on and focus areas span. */
    @Nullable
    @Override
    protected RectF getAreaFrame() {
        Rect region = previewedRegion();
        return region == null ? null : new RectF(region);
    }

    @Nullable
    private Rect activeArraySize() {
        try {
            return characteristicsOf(getActiveCamera())
                    .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        } catch (CameraAccessException | RuntimeException error) {
            if (DEBUG) Log.d(TAG, "Camera cannot report its active array", error);
            return null;
        }
    }

    @Override
    public void takePicture(File file) {
        if (file == null) {
            throw new IllegalArgumentException("Picture destination cannot be null");
        }
        // A format change rebuilds the session, as a renderer coming or going does, and the camera
        // configures the new one on its own schedule, so a caller who sets a format and takes a
        // picture on the next line arrives before the session that can honour it exists. It waits
        // rather than failing for a reason the caller cannot see, as it does for any session on
        // its way, such as one rebuilt for a stream coming or going.
        if (mAwaitingStillSession || isSessionComing() || isReopening()) {
            awaitSessionThenCapture(file);
            return;
        }
        if (!hasLiveSession()) {
            Log.w(TAG, "Cannot take picture before Camera2 preview is ready");
            onImageFailed(notOpenError("The camera is not ready for a picture"));
            return;
        }

        if (Build.VERSION.SDK_INT >= 31 && mActiveSession instanceof ExtensionSession) {
            boolean mayRetake = file != mRetakenPicture;
            mRetakenPicture = null;
            ((ExtensionSession) mActiveSession).takePicture(file, mCameraDevice, mayRetake);
        } else if (mActiveSession instanceof PictureSession) {
            PictureSession pictureSession = (PictureSession) mActiveSession;
            pictureSession.takePicture(file, mCameraDevice, mCaptureSession);
        } else {
            // A recording on a camera that cannot take a picture beside it, or a stream.
            onImageFailed(new CameraError.UnsupportedFeature(
                    "This camera cannot take a picture in its current mode"));
        }
    }

    @Override
    protected void startBurst(@NonNull Burst burst) {
        // A burst waits for the session a new format needs, as takePicture does.
        if ((mAwaitingStillSession || isSessionComing() || isReopening())
                && mPendingBurst == null && mPendingPictureFile == null) {
            awaitSessionThenBurst(burst);
            return;
        }
        if (mCaptureSession == null || mActiveSession == null || mCameraDevice == null
                || mIsPaused || mIsRecording || !(mActiveSession instanceof PictureSession)
                || mPendingBurst != null || mPendingPictureFile != null) {
            Log.w(TAG, "Cannot take a burst before Camera2 preview is ready");
            burst.end();
            return;
        }
        ((PictureSession) mActiveSession).startBurst(burst, mCameraDevice, mCaptureSession);
    }

    /** What the camera says it can write at the still's size, one picture after another. */
    @Override
    protected float getReportedBurstRate() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        if (!(mActiveSession instanceof PictureSession) || characteristics == null) {
            return 0f;
        }
        return ((PictureSession) mActiveSession).getReportedBurstRate(
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @Override
    public void startRecording(File file) {
        if (file == null) {
            throw new IllegalArgumentException("Video destination cannot be null");
        }
        if (mIsRecording || mHeldRecording != null) {
            Log.w(TAG, "Ignoring duplicate Camera2 recording request");
            return;
        }
        if (isReopening()) {
            // Made here, under this method's microphone requirement, so the later start needs no
            // other. Should the permission be gone by the time the camera is open, the recording
            // fails as one asked for without it does.
            mHeldRecording = () -> {
                if (ContextCompat.checkSelfPermission(getContext(),
                        Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    onVideoFailed(new CameraError.PermissionDenied(
                            Manifest.permission.RECORD_AUDIO));
                    return;
                }
                startRecording(file);
            };
            return;
        }
        if (mCameraDevice == null || !mIsOpen) {
            onVideoFailed(notOpenError("The camera is not open to record"));
            return;
        }

        VideoSession.HighSpeed highSpeed = null;
        int slowMotionFrameRate = getSlowMotionFrameRate();
        if (slowMotionFrameRate > 0 && getTimeLapseSpeed() > 1) {
            // A recording cannot play both faster and slower than it happened, and recording it at
            // either speed alone is a speed nobody asked for.
            String reason = "A recording cannot be both a time-lapse and slow motion";
            Log.w(TAG, reason);
            onVideoFailed(new CameraError.UnsupportedFeature(reason));
            return;
        }
        if (slowMotionFrameRate > 0) {
            // Refused rather than recorded at the normal rate, which would be a file that plays
            // at a speed nobody asked for. A renderer would have to draw every frame at the
            // camera's full rate into a session that has room for nothing but the preview and the
            // recorder, so frames being drawn refuse it too.
            boolean drawing = getEffect() != null;
            // The concurrent stream table, which a camera beside another streams within, has no
            // high-speed session.
            highSpeed = drawing || mBesideOthers ? null : highSpeedFor(slowMotionFrameRate);
            if (highSpeed == null) {
                String reason = "This camera cannot record slow motion at " + slowMotionFrameRate
                        + " frames a second" + (drawing ? " while frames are drawn"
                        : mBesideOthers ? " beside another camera" : "");
                Log.w(TAG, reason);
                onVideoFailed(new CameraError.UnsupportedFeature(reason));
                return;
            }
        }

        // Before the session sets its recorder up, which leaves out sound recorded apart.
        prepareRecordingSound(file);
        mIsRecording = true;
        mRecordingPaused = false;
        // Both sessions size the preview alike, so this is a no-op unless a camera gives the
        // recording's session another preview, as a slow-motion session can; then the preview is
        // carried across, not snapped.
        expectPreviewTransition();
        setSession(new VideoSession(this, file, streamBesideRecording(), highSpeed));
    }

    /**
     * An HDR recording drawn in HLG, through an effect or a renderer of its own, is written by an
     * {@link HlgRecorder}, which reads the microphone itself, through the app's processors, from
     * its input and its direction.
     */
    @Override
    protected boolean recordsSoundItself(boolean processing, boolean input, boolean direction) {
        if (recordsHdr() && drawsHdrRecordingInHlg()) {
            return true;
        }
        return super.recordsSoundItself(processing, input, direction);
    }

    /** The stream a recording carries: the attached one, unless this camera has refused it. */
    @Nullable
    private VideoRecorder.SurfaceProvider streamBesideRecording() {
        if (mActiveCamera != null && mStreamBesideRecordingRefused.contains(mActiveCamera)) {
            return null;
        }
        return mStreamProvider;
    }

    @Override
    public void stopRecording() {
        if (mHeldRecording != null) {
            mHeldRecording = null;
            onVideoFailed(new CameraError.Cancelled(
                    "The recording was stopped before the camera was open again"));
            return;
        }
        mIsRecording = false;
        mRecordingPaused = false;
        // The session after the recording carries the stream.
        mStreamAwaitsRecording = false;
        expectPreviewTransition();
        setSession(createIdleSession());
    }

    /**
     * Whether a recording runs, or waits for the camera to reopen, as one asked of the other
     * backends counts from when it is asked for.
     */
    @Override
    public boolean isRecording() {
        return mIsRecording || mHeldRecording != null;
    }

    /**
     * MediaRecorder pauses from API 24, but until API 30 it resumes with the sound it had queued
     * before the pause still to encode. Stamped from before the pause, that sound lands behind
     * what was already written, the file's writer gives up on it, and stop() fails: the
     * recording is lost. So a recording pauses here from API 30.
     *
     * <p>A time-lapse a renderer draws pauses from API 24: it records no sound, and it pauses its
     * own schedule rather than the recorder. One the camera writes straight into MediaRecorder,
     * where GL will not run, pauses the recorder, from API 30 as any recording does. The
     * recording in progress answers for itself, and the settings the next one would start with
     * otherwise.</p>
     */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.N)
    @Override
    public boolean isRecordingPauseSupported() {
        if (Build.VERSION.SDK_INT >= 30) {
            return true;
        }
        if (Build.VERSION.SDK_INT < 24) {
            return false;
        }
        if (mIsRecording) {
            VideoSession session = mActiveSession instanceof VideoSession
                    ? (VideoSession) mActiveSession : recordingSession();
            return session != null && session.drawsTimeLapse();
        }
        return getTimeLapseSpeed() > 1 && getSlowMotionFrameRate() == 0 && isGlAvailable();
    }

    @MainThread
    @Override
    public void pauseRecording() {
        if (!isRecordingPauseSupported()) {
            return;
        }
        mRecordingPaused = true;
        // The session holding it, which during a lens switch is the one waiting for the next
        // camera: it shares the recorder.
        VideoSession holder = recordingSession();
        if (holder != null) {
            holder.pauseRecording();
        }
    }

    @MainThread
    @Override
    public void resumeRecording() {
        if (Build.VERSION.SDK_INT < 24) {
            return;
        }
        mRecordingPaused = false;
        VideoSession holder = recordingSession();
        if (holder != null) {
            holder.resumeRecording();
        }
    }

    @Override
    public boolean isRecordingPaused() {
        return mIsRecording && mRecordingPaused;
    }

    @Override
    public void showVideoConfirmation(File file) {
        super.showVideoConfirmation(file);
        mIsRecording = false;
        mRecordingPaused = false;
    }

    @Override
    public void onVideoFailed(@NonNull CameraError error) {
        super.onVideoFailed(error);
        mIsRecording = false;
        mRecordingPaused = false;
    }

    /**
     * Carries the stream in every session from here on, starting with one built now. A recording
     * under way is carried on into a session built with the stream beside it, as a lens switch
     * carries one to the other camera, so frames asked for during a recording come while it
     * runs. One that cannot be carried, such as a slow-motion or HDR recording, is left alone,
     * and the stream joins the session built when it ends. A recording started after this
     * carries it.
     */
    @MainThread
    @Override
    protected void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
        mStreamProvider = withFramesShared(surfaceProvider);
        if (!isRecording()) {
            setSession(newPictureSession());
            return;
        }
        mStreamAwaitsRecording = !carryRecordingToStream();
    }

    /**
     * Carries the recording under way on into a session built with the attached stream beside
     * it, unless its session feeds that stream already.
     *
     * @return whether the recording's session feeds the stream, or the one built in its place
     *     will; false where the recording is not yet running in a session it can be handed on
     *     from, or cannot be handed on at all
     */
    @MainThread
    private boolean carryRecordingToStream() {
        VideoRecorder.SurfaceProvider stream = streamBesideRecording();
        if (stream == null) {
            // None attached, or a camera that refused one beside a recording, whose stream
            // joins the session after it.
            return true;
        }
        if (!(mActiveSession instanceof VideoSession)) {
            return false;
        }
        VideoSession recording = (VideoSession) mActiveSession;
        if (recording.feedsStream(stream)) {
            return true;
        }
        VideoSession.Carried carried = recording.handOnRecordingToThisCamera();
        if (carried == null) {
            return false;
        }
        setSession(new VideoSession(this, carried, stream));
        return true;
    }

    /**
     * Hears from the recording's session that the recording runs in it, its recorder started or
     * taken over from the camera before a lens switch: a stream that was waiting for that is
     * carried into it now. Posted, since the session is in the middle of a callback of its own.
     */
    @MainThread
    void onRecordingRunning(@NonNull VideoSession session) {
        if (!mStreamAwaitsRecording) {
            return;
        }
        mHandler.post(() -> {
            if (mStreamAwaitsRecording && mActiveSession == session && isRecording()) {
                mStreamAwaitsRecording = !carryRecordingToStream();
            }
        });
    }

    /**
     * The stream sessions carry once another is attached. It takes the place of the one before,
     * except that a frame stream attached beside another of the same format shares its frames,
     * since a session has room for one stream and both would read the same frames: text
     * recognition beside frame analysis, say.
     */
    @MainThread
    @NonNull
    private VideoRecorder.SurfaceProvider withFramesShared(
            @NonNull VideoRecorder.SurfaceProvider attached) {
        VideoRecorder.SurfaceProvider current = mStreamProvider;
        if (current == attached || !(attached instanceof FrameStream.FrameSurfaceProvider)
                || !(current instanceof FrameStream.FrameSurfaceProvider)) {
            return attached;
        }
        FrameStream.FrameSurfaceProvider frames = (FrameStream.FrameSurfaceProvider) attached;
        SharedFrames shared = mSharedFrames;
        if (shared != null) {
            if (current != shared || !shared.canShareWith(frames)) {
                return attached;
            }
            shared.add(frames);
            return shared;
        }
        FrameStream.FrameSurfaceProvider first = (FrameStream.FrameSurfaceProvider) current;
        if (first.getImageFormat() != frames.getImageFormat()) {
            return attached;
        }
        mSharedFrames = new SharedFrames(first, frames);
        return mSharedFrames;
    }

    /** Lets the stream go, unless another has taken its place since. */
    @MainThread
    @Override
    protected void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
        detachStream(surfaceProvider, () -> {});
    }

    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Override
    protected void detachSurface(@NonNull VideoRecorder.SurfaceProvider surfaceProvider,
            @NonNull Runnable released) {
        detachStream(surfaceProvider, released);
    }

    /**
     * Lets the stream go, unless another has taken its place since, and runs {@code released}
     * once the camera no longer fills it.
     *
     * <p>A recording carrying the stream is never cut short, so the stream leaves the recording's
     * requests rather than its session, and is let go once a frame is captured without it.
     * Otherwise the session is rebuilt without the stream, which stops it at once.</p>
     */
    @MainThread
    private void detachStream(@NonNull VideoRecorder.SurfaceProvider surfaceProvider,
            @NonNull Runnable released) {
        SharedFrames shared = mSharedFrames;
        if (shared != null && shared.remove(surfaceProvider)) {
            if (!shared.isEmpty()) {
                // The rest go on sharing the camera's frames, and this one is handed no more.
                released.run();
                return;
            }
            // The last of them, so the shared frames go as a stream of their own would, and
            // close once the camera no longer fills them.
            mSharedFrames = null;
            detachStream(shared, () -> {
                shared.close();
                released.run();
            });
            return;
        }
        for (Session session : new Session[] {mActiveSession, mRegisteringSession}) {
            if (session instanceof VideoSession
                    && ((VideoSession) session).feedsStream(surfaceProvider)) {
                if (mStreamProvider == surfaceProvider) {
                    mStreamProvider = null;
                }
                // A recording still being configured has filled nothing yet.
                boolean configured = session == mActiveSession;
                ((VideoSession) session).stopFeedingStream(
                        configured ? mCameraDevice : null,
                        configured ? mCaptureSession : null,
                        released);
                return;
            }
        }
        if (mStreamProvider == surfaceProvider) {
            mStreamProvider = null;
            if (!isRecording()) {
                setSession(createIdleSession());
            }
        }
        // The session the stream was in stops on the closing thread, writing into the stream's
        // surface until it has.
        runOnceRetired(released);
    }

    void transformPreview(int previewWidth, int previewHeight) throws CameraAccessException {
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (previewWidth <= 0 || previewHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            if (DEBUG) Log.w(TAG, "Skipping preview transform for zero-sized surface");
            return;
        }
        int displayOrientation = getDisplayRotation();
        int cameraOrientation = getSensorOrientation(getActiveCamera());
        int bufferWidth = previewWidth;
        int bufferHeight = previewHeight;

        // Camera2 rotates the preview to always face in portrait mode, even if the phone is
        // currently in landscape. This is great for portrait mode, because there's less work to be done.
        // It's less great for landscape, because we have to undo it. Without any matrix modifications,
        // the preview will be smushed into the aspect ratio of the view.
        Matrix matrix = new Matrix();

        // Camera2 reverses the preview width/height.
        if (cameraOrientation != 0 && cameraOrientation != 180) {
            int temp = previewWidth;
            previewWidth = previewHeight;
            previewHeight = temp;
        }

        // We want to find the aspect ratio of the preview. Our goal is to stretch the image in
        // our SurfaceView to match this ratio, so that the image doesn't looked smushed.
        // This means the edges of the preview will be cut off.
        float aspectRatio = (float) previewHeight / (float) previewWidth;
        int newWidth, newHeight;
        if (viewHeight > viewWidth * aspectRatio) {
            newWidth = (int) Math.ceil(viewHeight / aspectRatio);
            newHeight = viewHeight;
        } else {
            newWidth = viewWidth;
            newHeight = (int) Math.ceil(viewWidth * aspectRatio);
        }

        // For portrait, we've already been mostly stretched. For landscape, our image is rotated 90 degrees.
        // Think of it as a sideways squished photo. We want to first streeeetch the height of the photo
        // until it matches the aspect ratio we originally expected. Now we're no longer stretched
        // (although we're wildly off screen, with only the far left sliver of the photo still
        // visible on the screen, and our picture is still sideways).
        float scaleX = (float) newWidth / (float) viewWidth;
        float scaleY = (float) newHeight / (float) viewHeight;

        // However, we've actually stretched too much. The height of the picture is currently the
        // width of our screen. When we rotate the picture, it'll be too large and we'll end up
        // cropping a lot of the picture. That's what this step is for. We scale down the image so
        // that the height of the photo (currently the width of the phone) becomes the height we
        // want (the height of the phone, or slightly bigger, depending on aspect ratio).
        float scale = 1f;
        if (displayOrientation == 90 || displayOrientation == 270) {
            boolean cropHeight = viewWidth > newHeight * viewHeight / newWidth;
            if (cropHeight) {
                // If we're cropping the top/bottom, then we want the widths to be exact
                scale = (float) viewWidth / newHeight;
            } else {
                // If we're cropping the left/right, then we want the heights to be exact
                scale = (float) viewHeight / newWidth;
            }
            newWidth = (int) Math.ceil(newWidth * scale);
            newHeight = (int) Math.ceil(newHeight * scale);
            scaleX *= scale;
            scaleY *= scale;
        }

        // Because we scaled the preview beyond the bounds of the view, we need to crop some of it.
        // By translating the photo over, we'll move it into the center.
        int translateX = (int) Math.ceil((viewWidth - newWidth) / 2d);
        int translateY = (int) Math.ceil((viewHeight - newHeight) / 2d);

        // Due to the direction of rotation (90 vs 270), a 1 pixel offset can either put us
        // exactly where we want to be, or it can put us 1px lower than we wanted. This is error
        // correction for that.
        if (displayOrientation == 270) {
            translateX = (int) Math.floor((viewWidth - newWidth) / 2d);
            translateY = (int) Math.floor((viewHeight - newHeight) / 2d);
        }

        // Finally, with our photo scaled and centered, we apply a rotation.
        int rotation = -displayOrientation;

        matrix.setScale(scaleX, scaleY);
        matrix.postTranslate(translateX, translateY);
        matrix.postRotate(rotation, (int) Math.ceil(viewWidth / 2d), (int) Math.ceil(viewHeight / 2d));

        if (DEBUG) {
            Log.d(TAG, format("transformPreview: displayOrientation=%s, cameraOrientation=%s, "
                            + "viewWidth=%s, viewHeight=%s, viewAspectRatio=%s, previewWidth=%s, previewHeight=%s, previewAspectRatio=%s, "
                            + "newWidth=%s, newHeight=%s, scaleX=%s, scaleY=%s, scale=%s, "
                            + "translateX=%s, translateY=%s, rotation=%s",
                    displayOrientation, cameraOrientation, viewWidth, viewHeight,
                    ((float) viewHeight / (float) viewWidth), previewWidth, previewHeight, aspectRatio,
                    newWidth, newHeight, scaleX, scaleY, scale, translateX, translateY, rotation));
        }

        setPreviewTransform(matrix, bufferWidth, bufferHeight);

        FrameRenderThread effect = mEffect;
        if (effect != null) {
            // The preview is turned for the display here, so this is also where how every frame
            // is shown changes, and with it which way round a renderer's drawing goes.
            effect.setShownOrientation(getRelativeCameraOrientation(), isUsingFrontFacingCamera());
        }
    }

    @Override
    protected int getRelativeCameraOrientation() {
        return getRelativeCameraOrientation(getDisplayRotation());
    }

    /**
     * {@link #getRelativeCameraOrientation()} for the display turned this far, which a recording
     * carried on to this camera is worked out for: the display as it was when it started.
     */
    int getRelativeCameraOrientation(int displayRotation) {
        try {
            return getRelativeImageOrientation(displayRotation,
                    getSensorOrientation(getActiveCamera()), isUsingFrontFacingCamera(), false);
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "Failed to query camera", e);
            return 0;
        }
    }

    @NonNull
    String getActiveCamera() throws CameraAccessException {
        String[] cameraIds = getAvailableCameraIds();
        if (mActiveCamera != null) {
            for (String cameraId : cameraIds) {
                if (cameraId.equals(mActiveCamera)) {
                    return cameraId;
                }
            }
            Log.w(TAG, "Previously selected camera is no longer available: " + mActiveCamera);
            mActiveCamera = null;
        }
        String backFacing = preferredCamera(cameraIds, CameraCharacteristics.LENS_FACING_BACK);
        if (backFacing != null) {
            return backFacing;
        }
        String anyCamera = preferredCamera(cameraIds, null);
        return anyCamera == null ? cameraIds[0] : anyCamera;
    }

    /**
     * The camera we would rather open, among those matching a lens facing.
     *
     * <p>Ranked by {@link #devicePreference}, so a built-in sensor wins over a USB webcam or a
     * virtual camera that happens to be listed first or to report the same lens facing.</p>
     *
     * @param lensFacing the facing to match, or null for any
     */
    @Nullable
    private String preferredCamera(@NonNull String[] cameraIds, @Nullable Integer lensFacing) {
        String best = null;
        int bestPreference = Integer.MAX_VALUE;
        for (String cameraId : cameraIds) {
            try {
                if (lensFacing != null) {
                    Integer facing = characteristicsOf(cameraId)
                            .get(CameraCharacteristics.LENS_FACING);
                    if (facing == null || !facing.equals(lensFacing)) {
                        continue;
                    }
                }
                int preference = devicePreference(cameraId);
                if (preference < bestPreference) {
                    best = cameraId;
                    bestPreference = preference;
                }
            } catch (CameraAccessException | RuntimeException error) {
                Log.w(TAG, "Unable to inspect camera " + cameraId, error);
            }
        }
        return best;
    }

    /**
     * How much we prefer a camera when nothing has been chosen yet, lowest first.
     *
     * <p>INFO_DEVICE_TYPE arrives in API 37 and is the first way to tell a built-in sensor from a
     * USB webcam or a virtual camera. Before it, every entry in the list looked alike, so a
     * plugged-in webcam reporting itself as back-facing could become the default camera. External
     * and virtual cameras stay in the list for {@link #toggleCamera()} to reach; they just stop
     * being picked by default.</p>
     */
    private int devicePreference(@NonNull String cameraId) throws CameraAccessException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) {
            return 0;
        }
        Integer deviceType = characteristicsOf(cameraId)
                .get(CameraCharacteristics.INFO_DEVICE_TYPE);
        if (deviceType == null) {
            return 1;
        }
        switch (deviceType) {
            case CameraMetadata.INFO_DEVICE_TYPE_BUILT_IN:
                return 0;
            case CameraMetadata.INFO_DEVICE_TYPE_UNKNOWN:
                return 1;
            case CameraMetadata.INFO_DEVICE_TYPE_EXTERNAL:
            case CameraMetadata.INFO_DEVICE_TYPE_VIRTUAL:
            default:
                return 2;
        }
    }

    private String[] getAvailableCameraIds() throws CameraAccessException {
        String[] cameraIds = mCameraManager.getCameraIdList();
        if (cameraIds.length == 0) {
            throw new IllegalStateException("No cameras are available on this device");
        }
        return cameraIds;
    }

    private boolean supportsFocus(String cameraId) throws CameraAccessException {
        CameraCharacteristics characteristics = characteristicsOf(cameraId);
        Integer maxRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        return maxRegions != null && maxRegions >= 1;
    }

    /** Whether this camera's auto-exposure takes a region to meter. */
    private boolean supportsMetering(String cameraId) throws CameraAccessException {
        CameraCharacteristics characteristics = characteristicsOf(cameraId);
        Integer maxRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        return maxRegions != null && maxRegions >= 1;
    }

    private boolean isFrontFacing(String cameraId) throws CameraAccessException {
        CameraCharacteristics characteristics = characteristicsOf(cameraId);
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        return facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
    }

    private boolean isBackFacing(String cameraId) throws CameraAccessException {
        CameraCharacteristics characteristics = characteristicsOf(cameraId);
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        return facing != null && facing == CameraCharacteristics.LENS_FACING_BACK;
    }

    private int getSensorOrientation(String cameraId) throws CameraAccessException {
        CameraCharacteristics characteristics = characteristicsOf(cameraId);
        Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        return orientation == null ? 0 : orientation;
    }

    @Nullable
    @Override
    protected LensGeometry getLensGeometry() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        if (characteristics == null) {
            return null;
        }
        return LensGeometry.ofCamera2(
                characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS),
                characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
                characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE),
                characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                getZoomRatio());
    }

    @Override
    protected int getSensorOrientation() {
        try {
            return getSensorOrientation(getActiveCamera());
        } catch (CameraAccessException | RuntimeException e) {
            return 0;
        }
    }

    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @Override
    protected boolean isCameraClockRealtime() {
        return isRealtime(getCameraCharacteristics());
    }

    /** Whether a motion stream runs, which the sessions ask the camera's lens shifts for. */
    boolean streamsMotion() {
        return isMotionStreaming();
    }

    /** The camera a lens was read from, which {@link #mCalibrationLens} is for, or null. */
    @Nullable
    private volatile CameraCharacteristics mCalibrationCamera;

    /** What {@link #mCalibrationCamera} says of its lens, or null. */
    @Nullable
    private volatile FrameCalibration.Lens mCalibrationLens;

    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @Nullable
    @Override
    protected FrameCalibration.Lens getCalibrationLens() {
        CameraCharacteristics characteristics = getCameraCharacteristics();
        if (characteristics == null) {
            return null;
        }
        if (characteristics != mCalibrationCamera) {
            mCalibrationLens = FrameCalibration.lens(characteristics::get);
            mCalibrationCamera = characteristics;
        }
        return mCalibrationLens;
    }

    /** A camera that reports its lens's shifts is asked for them only while a stream runs. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    @Override
    protected void onMotionStreamChanged() {
        if (Build.VERSION.SDK_INT >= 28 && offersOisData(getCameraCharacteristics())) {
            reissueRepeatingRequest("the lens's shifts");
        }
    }

    /** Whether a camera stamps its frames on the elapsed-realtime clock. */
    static boolean isRealtime(@Nullable CameraCharacteristics characteristics) {
        Integer source = characteristics == null ? null
                : characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        return source != null
                && source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
    }

    Handler getHandler() {
        return mHandler;
    }

    @Override
    public Parcelable onSaveInstanceState() {
        Bundle state = new Bundle();
        state.putString(EXTRA_DEVICE_ID, mActiveCamera);
        return state;
    }

    @Override
    public void onRestoreInstanceState(Parcelable state) {
        if (state instanceof Bundle) {
            mActiveCamera = ((Bundle) state).getString(EXTRA_DEVICE_ID);
        }
    }

    @Override
    public void onLayoutChanged() {
        if (mActiveSession != null) {
            try {
                mActiveSession.onLayoutChanged();
            } catch (CameraAccessException | RuntimeException e) {
                Log.e(TAG, "Failed to adjust the camera after a layout change", e);
            }
        }
    }

    /**
     * A camera that has been closed, kept open for a picture whose shutter had fired.
     *
     * <p>Closing the device discards a capture in flight, so the device, its capture session and
     * the picture session all stay open, the preview stopped, until the frame reaches its reader
     * or the camera gives up on it. Then they close as they would have. Runs as its own timeout.
     * </p>
     */
    private final class PictureDrain implements Runnable {
        /** The device the picture is coming from. */
        final CameraDevice mDevice;

        /** The configured session the picture's request went to. */
        private final CameraCaptureSession mCaptureSession;

        /** The session whose reader the picture arrives in. */
        private final PictureSession mSession;

        /** The effect that may still be drawing the picture, stopped once it is in; or null. */
        @Nullable
        private final FrameRenderThread mEffect;

        PictureDrain(@NonNull CameraDevice device, @NonNull CameraCaptureSession captureSession,
                @NonNull PictureSession session, @Nullable FrameRenderThread effect) {
            mDevice = device;
            mCaptureSession = captureSession;
            mSession = session;
            mEffect = effect;
        }

        @UiThread
        void start() {
            mSession.setOnPictureSettledListener(this::finish);
            mSession.onCameraClosing();
            try {
                mCaptureSession.stopRepeating();
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "Failed to stop the preview of a closing camera", e);
            }
            mHandler.postDelayed(this, FINISH_PICTURE_TIMEOUT_MILLIS);
        }

        @UiThread
        @Override
        public void run() {
            Log.w(TAG, "A closed camera never delivered the picture it was kept open for");
            finish();
        }

        /** Closes everything, failing the picture if its frame never came. */
        @UiThread
        void finish() {
            if (mPictureDrain != this) {
                return;
            }
            mPictureDrain = null;
            mHandler.removeCallbacks(this);
            mSession.setOnPictureSettledListener(null);
            if (mEffect != null) {
                // Before the session, because it draws into surfaces the session owns.
                mEffect.stop();
            }
            try {
                mCaptureSession.close();
            } catch (RuntimeException e) {
                Log.e(TAG, "Failed to close Camera2 capture session", e);
            }
            closeSession(mSession);
            // Off the main thread, as every close is: a lens switch or an open waiting on this
            // device hears of it through onClosed.
            mClosingDevice = mDevice;
            DeviceCloser.close(mDevice);
        }
    }

    /**
     * A session has multiple surfaces for the camera to draw to.
     */
    interface Session {
        /**
         * Whether this session is a constrained high-speed one, which is a kind of session
         * rather than a setting on one, so it is asked before the session is made.
         */
        default boolean isHighSpeed() {
            return false;
        }

        /**
         * Whether the camera may still draw into this session's surfaces once an abort of its
         * camera session has returned, so they are let go of only once that camera session has
         * closed. A camera at high speed can hand back the batch it holds after the abort: the
         * Galaxy S25 Ultra's did so 90 ms later, and an encoder let go of meanwhile left the
         * camera refusing every session after.
         */
        default boolean isDrawnIntoAfterAbort() {
            return isHighSpeed();
        }

        void initialize(@NonNull StreamConfigurationMap map) throws CameraAccessException;

        /** The dynamic range profile an output streams in. */
        default long getDynamicRangeProfile(@NonNull Surface surface) {
            return STANDARD_PROFILE;
        }

        /**
         * What an output's stream is for, which the camera tunes it for where it can be told, or
         * {@link #DEFAULT_STREAM_USE_CASE} to leave that to the camera.
         */
        default long getStreamUseCase(@NonNull Surface surface) {
            return DEFAULT_STREAM_USE_CASE;
        }

        void onLayoutChanged() throws CameraAccessException;
        @NonNull List<Surface> getSurfaces();
        void setMeteringRectangle(@Nullable MeteringRectangle meteringRectangle);
        @Nullable MeteringRectangle getMeteringRectangle();
        void setCropRegion(@Nullable Rect region);
        @Nullable Rect getCropRegion();
        void setZoomRatio(@Nullable Float zoomRatio);
        @Nullable Float getZoomRatio();
        /** The ratios this session can zoom between, or null for the camera's own range. */
        @Nullable Range<Float> getZoomRatioRange();
        void onAvailable(@NonNull CameraDevice cameraDevice, @NonNull CameraCaptureSession session) throws CameraAccessException;
        void onInvalidate(@NonNull CameraDevice cameraDevice, @NonNull CameraCaptureSession session) throws CameraAccessException;
        void close();
    }
}
