package com.xlythe.view.camera.v2;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.location.Location;
import android.os.Build;
import android.os.Handler;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ManualExposure;
import com.xlythe.view.camera.ExifCaptureParameters;
import com.xlythe.view.camera.FrameCalibration;
import com.xlythe.view.camera.LensShifts;
import com.xlythe.view.camera.WhiteBalanceRequest;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;

import static com.xlythe.view.camera.ICameraModule.DEBUG;
import static com.xlythe.view.camera.ICameraModule.TAG;

@RequiresApi(21)
abstract class SessionImpl implements Camera2Module.Session {
    static final Size SIZE_4K = new Size(3840, 2160);
    static final Size SIZE_1080P = new Size(1920, 1080);
    static final Size SIZE_720P = new Size(1280, 720);
    static final Size SIZE_480P = new Size(640, 480);

    private final Camera2Module mCamera2Module;

    /** A frame at 30 frames a second, in nanoseconds. */
    static final long THIRTIETH_NANOS = 33_333_333L;

    /** The longest a preview frame is exposed for a manual exposure: a fifteenth of a second. */
    static final long PREVIEW_FRAME_NANOS = 66_666_667L;

    @Nullable
    MeteringRectangle mMeteringRectangle;

    @Nullable
    Rect mCropRegion;

    /** Zoom as a ratio across the camera's whole range, which can switch physical lenses. */
    @Nullable
    Float mZoomRatio;

    /**
     * The auto-exposure state the preview last reported, which says whether auto flash will
     * fire. Written on the camera's thread, read on whichever takes the picture.
     */
    @Nullable
    private volatile Integer mAeState;

    /**
     * The physical camera the preview last said it was streaming from, on a logical camera that
     * switches lenses as it zooms; null until it says, and below API 29, where it can't.
     */
    @Nullable
    private volatile String mActivePhysicalCameraId;

    /**
     * Whether the torch is lit in place of the flash for a picture being taken, on a phone whose
     * flash misbehaves. Every request carries it until the picture is in.
     */
    private boolean mTorchAsFlash;

    /**
     * How many of this session's repeating frames the camera has completed, counted only where
     * the repeating request asks for results: on a phone whose pictures wait for the first few,
     * those are asked for until they are in.
     */
    private int mRepeatingFrames;

    SessionImpl(Camera2Module camera2Module) {
        mCamera2Module = camera2Module;
    }

    void transformPreview(int width, int height) throws CameraAccessException {
        mCamera2Module.transformPreview(width, height);
    }

    @NonNull
    Handler getHandler() {
        return mCamera2Module.getHandler();
    }

    /**
     * The module this session belongs to, for the few things a session asks it directly.
     *
     * <p>Most of what a session needs is already forwarded by a named method here. This is for
     * the pieces that are about the module itself rather than about a setting - the GL pipeline
     * the camera may be writing into, and the context a file is saved with.</p>
     */
    @NonNull
    Camera2Module getModule() {
        return mCamera2Module;
    }

    @NonNull
    Context getContext() {
        return mCamera2Module.getContext();
    }

    boolean hasFlash() {
        return mCamera2Module.hasFlash();
    }

    /** The flash strategy, which is OFF while a photo mode is on: a mode never fires it. */
    CameraView.Flash getFlash() {
        return mCamera2Module.getEffectiveFlash();
    }

    boolean isZeroShutterLagSupported() {
        return mCamera2Module.isZeroShutterLagSupported();
    }

    @Nullable
    Integer getAeState() {
        return mAeState;
    }

    /** The physical camera the preview last said it was streaming from, or null. */
    @Nullable
    String getActivePhysicalCameraId() {
        return mActivePhysicalCameraId;
    }

    /** Lights the torch in place of the flash on every request from now on, or stops. */
    @MainThread
    void setTorchAsFlash(boolean torchAsFlash) {
        mTorchAsFlash = torchAsFlash;
    }

    /** Whether the torch is lit in place of the flash for a picture being taken. */
    @MainThread
    boolean isTorchAsFlash() {
        return mTorchAsFlash;
    }

    /**
     * Whether a picture sent now has to wait for more of the preview's frames, on a phone where a
     * still sent too soon after the preview starts fails.
     */
    @MainThread
    boolean awaitsRepeatingFrames() {
        return mRepeatingFrames < Camera2Quirks.repeatingFramesBeforeStill(
                mCamera2Module.getCameraCharacteristics());
    }

    /**
     * The sizes that fit inside a bound, or all of them when none do.
     *
     * <p>Falling back to all of them rather than to nothing matters: a bound no size fits is a
     * reason to pick badly, not a reason to have no output at all.</p>
     */
    @NonNull
    static List<Size> within(@NonNull List<Size> sizes, @Nullable Size maxSize) {
        if (maxSize == null) {
            return sizes;
        }
        List<Size> fitting = new ArrayList<>(sizes.size());
        for (Size size : sizes) {
            if (size.getWidth() <= maxSize.getWidth() && size.getHeight() <= maxSize.getHeight()) {
                fitting.add(size);
            }
        }
        return fitting.isEmpty() ? sizes : fitting;
    }

    /**
     * Asks the camera for the faces it is tracking, when something wants them.
     *
     * <p>Face detection is a mode on the request rather than a one-off query, so it has to be on
     * the repeating preview request; the results then arrive with each completed frame.</p>
     */
    void applyFaceDetection(@NonNull CaptureRequest.Builder builder) {
        Integer mode = mCamera2Module.getFaceDetectMode();
        if (mode != null) {
            builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, mode);
        }
    }

    /**
     * The callback the repeating request needs, or null when nothing is listening.
     *
     * <p>A null callback is what the session passes by default: the camera then does not have to
     * deliver results at all, which is one fewer thing happening per frame.</p>
     */
    @Nullable
    CameraCaptureSession.CaptureCallback repeatingCallback() {
        boolean locked = mCamera2Module.holdsSettledAutoExposure();
        boolean settling = mCamera2Module.wantsSettleResults();
        boolean results = mCamera2Module.wantsFrameResults();
        boolean frameDetails = feedsFrameStream();
        boolean lensShifts = reportsLensShifts();
        boolean countsFrames = awaitsRepeatingFrames();
        if (mCamera2Module.getFaceDetectMode() == null && !mCamera2Module.isFocusPending()
                && !tracksExposure() && !locked && !settling && !results && !frameDetails
                && !lensShifts && !countsFrames) {
            return null;
        }
        return new CameraCaptureSession.CaptureCallback() {
            /** Whether the camera has been heard holding its exposure, which is said once. */
            private boolean mLockHeard;

            @Override
            public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
                mRepeatingFrames++;
                if (frameDetails) {
                    FrameCalibration.report(getModule(), result);
                }
                if (lensShifts && Build.VERSION.SDK_INT >= 28) {
                    LensShifts.report(getModule(), result);
                }
                if (mCamera2Module.getFaceDetectMode() != null) {
                    mCamera2Module.onFacesCaptured(result);
                }
                mCamera2Module.onFocusCaptured(result);
                if (settling) {
                    mCamera2Module.onSettleCaptured(result);
                }
                if (results) {
                    mCamera2Module.onFrameResult(result);
                }
                onPreviewCaptured(result);
                if (locked && !mLockHeard) {
                    mLockHeard = reportExposureLock(result);
                }
            }
        };
    }

    /**
     * Says once that the camera holds its exposure, when a result first reports it: the camera,
     * not just the request, is what a sweep's even frames depend on.
     *
     * @return whether it was said
     */
    private static boolean reportExposureLock(@NonNull CaptureResult result) {
        Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
        if (ae == null || ae != CaptureResult.CONTROL_AE_STATE_LOCKED) {
            return false;
        }
        Integer awb = result.get(CaptureResult.CONTROL_AWB_STATE);
        Log.i(TAG, awb != null && awb == CaptureResult.CONTROL_AWB_STATE_LOCKED
                ? "The camera holds its exposure and white balance"
                : "The camera holds its exposure");
        return true;
    }

    /**
     * Whether the preview's exposure has to be watched: to know whether auto flash will fire,
     * and to follow the metering a flash picture waits on.
     */
    private boolean tracksExposure() {
        return hasFlash() && getFlash() != CameraView.Flash.OFF;
    }

    /** Hears each preview frame's result, while anything is listening for them. */
    void onPreviewCaptured(@NonNull CaptureResult result) {
        mAeState = result.get(CaptureResult.CONTROL_AE_STATE);
        if (Build.VERSION.SDK_INT >= 29) {
            String physicalId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            if (physicalId != null) {
                mActivePhysicalCameraId = physicalId;
            }
        }
    }

    int getPictureQuality() {
        return mCamera2Module.getPictureQuality();
    }

    CameraView.PictureFormat getPictureFormat() {
        return mCamera2Module.getPictureFormat();
    }

    boolean isPictureFormatSupported(CameraView.PictureFormat format) {
        return mCamera2Module.isPictureFormatSupported(format);
    }

    @NonNull
    ExifCaptureParameters exifCaptureParameters() {
        return mCamera2Module.exifCaptureParameters();
    }

    /**
     * Whether the torch should be lit, which takes a camera with a flash to light, and no photo
     * mode on.
     */
    boolean isTorchLit() {
        return mCamera2Module.isTorchEnabled() && hasFlash() && !mCamera2Module.isInPhotoMode();
    }

    /**
     * Whether low-light boost should be asked for, which takes a camera that has it, and no photo
     * mode on.
     */
    boolean isLowLightBoostOn() {
        return mCamera2Module.isLowLightBoostEnabled() && mCamera2Module.isLowLightBoostSupported()
                && !mCamera2Module.isInPhotoMode();
    }

    /**
     * Chooses the auto-exposure mode, which the torch, low-light boost and the flash strategy
     * share.
     *
     * <p>Camera2 drives the flash through CONTROL_AE_MODE; FLASH_MODE is ignored unless the
     * auto-exposure routine has been told not to manage the flash itself. The mode also has to be
     * on the repeating preview request, because that is the only stream auto-exposure can converge
     * over before a still capture. AOSP's Camera2Basic applies it to both builders for the same
     * reason.</p>
     *
     * <p>The torch is FLASH_MODE_TORCH under plain ON, and it goes on a still as well, so that a
     * picture neither puts it out nor has the flash strategy fire over it. Low-light boost is an
     * auto-exposure mode of its own, so the flash strategy waits while it is on; the module never
     * leaves the torch and low-light boost on together. The torch lit in place of the flash, on a
     * phone whose flash misbehaves, goes on every request the same way.</p>
     *
     * @param withFlashStrategy whether the flash strategy belongs on this request. A recording
     *     leaves it off, since there is no still for the flash to fire for.
     */
    void applyAeMode(@NonNull CaptureRequest.Builder builder, boolean withFlashStrategy) {
        if (isTorchLit() || mTorchAsFlash) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
            return;
        }
        if (Build.VERSION.SDK_INT >= 35 && isLowLightBoostOn()) {
            builder.set(CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY);
            return;
        }
        if (withFlashStrategy) {
            applyFlash(builder);
        }
    }

    /**
     * Chooses the auto-exposure mode for a still: the preview's, except that a picture the flash
     * was asked to fire for gets it. Low-light boost steps aside for that one capture, as CameraX
     * suspends it for a flash capture.
     */
    void applyStillAeMode(@NonNull CaptureRequest.Builder builder) {
        if (!isTorchLit() && isLowLightBoostOn() && hasFlash()
                && getFlash() == CameraView.Flash.ON) {
            applyFlash(builder);
            return;
        }
        applyAeMode(builder, true /* withFlashStrategy */);
    }

    /**
     * Exposes at the app's ISO and for its exposure time, with the camera's automatic exposure
     * off, where the app set either. A frame of a preview or a recording can't take longer than
     * it is shown, so it is held to {@code maxFrameNanos}, the ISO making up the light, and runs
     * at 30 frames a second where its exposure allows.
     *
     * @param maxFrameNanos the longest a frame may be exposed, or 0 for a picture, which takes as
     *     long as the app asked
     */
    void applyManualExposure(@NonNull CaptureRequest.Builder builder, long maxFrameNanos) {
        ManualExposure exposure = mCamera2Module.manualExposure(maxFrameNanos);
        if (exposure == null) {
            return;
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, exposure.iso);
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure.exposureTimeNanos);
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, maxFrameNanos <= 0
                ? exposure.exposureTimeNanos
                : Math.max(exposure.exposureTimeNanos, THIRTIETH_NANOS));
        if (maxFrameNanos <= 0 && !isTorchLit() && hasFlash()
                && getFlash() == CameraView.Flash.ON) {
            // With auto-exposure off, the flash fires only when the request itself asks.
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE);
        }
    }

    /**
     * Applies exposure compensation, on every request so that a still and a recording are exposed
     * as the preview was.
     */
    void applyExposureCompensation(@NonNull CaptureRequest.Builder builder) {
        Integer index = mCamera2Module.getRequestedExposureCompensation();
        if (index != null) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, index);
        }
    }

    /**
     * Focuses the lens where the app asked, with autofocus off, on every request so that a still
     * and a recording are focused as the preview was. Asking for nothing leaves focus to the
     * camera.
     */
    void applyManualFocus(@NonNull CaptureRequest.Builder builder) {
        if (!mCamera2Module.isFocusManual()) {
            return;
        }
        float closest = mCamera2Module.getMinimumFocusDistance();
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE,
                Math.min(mCamera2Module.getFocusDistance(), closest));
    }

    /**
     * Balances white as the app asked, on every request so that a still and a recording are
     * coloured as the preview was. Asking for nothing leaves it to the camera.
     */
    void applyWhiteBalance(@NonNull CaptureRequest.Builder builder) {
        CameraCharacteristics characteristics = mCamera2Module.getCameraCharacteristics();
        if (characteristics == null) {
            return;
        }
        WhiteBalanceRequest request = WhiteBalanceRequest.of(characteristics,
                mCamera2Module.getWhiteBalance(), mCamera2Module.getColorTemperature(),
                mCamera2Module.getColorTint());
        if (request == null) {
            return;
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, request.awbMode);
        if (request.colorCorrectionMode != null) {
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, request.colorCorrectionMode);
        }
        if (request.gains != null) {
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, request.gains);
        }
        if (request.transform != null) {
            builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, request.transform);
        }
        if (Build.VERSION.SDK_INT >= 36) {
            applyColorTemperature(builder, request);
        }
    }

    @RequiresApi(36)
    private static void applyColorTemperature(@NonNull CaptureRequest.Builder builder,
            @NonNull WhiteBalanceRequest request) {
        if (request.colorTemperature != null) {
            builder.set(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE,
                    request.colorTemperature);
        }
        if (request.colorTint != null) {
            builder.set(CaptureRequest.COLOR_CORRECTION_COLOR_TINT, request.colorTint);
        }
    }

    /**
     * Holds auto-exposure and auto white balance where they have settled, while a sweep, the app
     * or a long press asks for it. Each is held only once it has settled in this session, so a
     * camera that has just opened holds what it reached rather than its first guess. A camera
     * that publishes that it cannot lock one is not asked to.
     */
    void applyExposureLock(@NonNull CaptureRequest.Builder builder) {
        boolean exposure = mCamera2Module.holdsSettledAutoExposure();
        boolean whiteBalance = mCamera2Module.holdsSettledAutoWhiteBalance();
        if (!exposure && !whiteBalance) {
            return;
        }
        CameraCharacteristics characteristics = mCamera2Module.getCameraCharacteristics();
        if (exposure && (Build.VERSION.SDK_INT < 23 || !Boolean.FALSE.equals(
                characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE)))) {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true);
        }
        if (whiteBalance && (Build.VERSION.SDK_INT < 23 || !Boolean.FALSE.equals(
                characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)))) {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, true);
        }
    }

    /**
     * Where focus and auto-exposure look: focus on the point last focused on, and exposure as
     * the app chose to meter. See {@link Camera2Module#meteringRegions}.
     */
    void applyRegions(@NonNull CaptureRequest.Builder builder) {
        if (mMeteringRectangle != null) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS,
                    new MeteringRectangle[]{focusRegion(mMeteringRectangle)});
        }
        MeteringRectangle[] metering = mCamera2Module.meteringRegions(mMeteringRectangle);
        if (metering != null) {
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering);
        }
    }

    /**
     * A request for frames an encoder takes, built from the record template.
     *
     * <p>Some phones get that template wrong: they lag, stretch, freeze or underexpose the preview
     * beside it, or record noise. CameraX sends those the preview's capture intent instead, or on
     * a TCL the preview's template, and so do we.</p>
     *
     * @param namesRecordIntent whether the request names the record intent itself rather than
     *     leaving it to the template, as a stream's does
     */
    @NonNull
    CaptureRequest.Builder newRecordingRequestBuilder(@NonNull CameraDevice device,
            boolean namesRecordIntent) throws CameraAccessException {
        CameraCharacteristics characteristics = mCamera2Module.getCameraCharacteristics();
        CaptureRequest.Builder builder = device.createCaptureRequest(
                Camera2Quirks.RECORD_TEMPLATE_UNDEREXPOSES.matches(characteristics)
                        ? CameraDevice.TEMPLATE_PREVIEW : CameraDevice.TEMPLATE_RECORD);
        if (Camera2Quirks.recordsWithPreviewIntent(characteristics)) {
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW);
        } else if (namesRecordIntent) {
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD);
        }
        return builder;
    }

    /**
     * The region autofocus is asked to focus on, which is the one asked for, except on a Samsung
     * front camera before API 33. That camera mirrors it, so it is mirrored first, across the
     * middle of the active array the module placed it on.
     */
    @NonNull
    MeteringRectangle focusRegion(@NonNull MeteringRectangle region) {
        CameraCharacteristics characteristics = mCamera2Module.getCameraCharacteristics();
        if (characteristics == null
                || !Camera2Quirks.FRONT_FOCUS_REGION_MIRRORED.matches(characteristics)) {
            return region;
        }
        Rect activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (activeArray == null) {
            return region;
        }
        Rect rect = region.getRect();
        int across = activeArray.left + activeArray.right;
        return new MeteringRectangle(new Rect(across - rect.right, rect.top,
                across - rect.left, rect.bottom), region.getMeteringWeight());
    }

    /**
     * Asks a LEGACY camera for a frame rate range that lets exposure lengthen in the dark, as
     * CameraX does, since its own holds it at 30 frames a second. For a repeating request that
     * asks for no range of its own.
     */
    void applyAeTargetFpsRange(@NonNull CaptureRequest.Builder builder) {
        Range<Integer> range =
                Camera2Quirks.aeTargetFpsRange(mCamera2Module.getCameraCharacteristics());
        if (range != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range);
        }
    }

    /**
     * The repeating request as this session builds it, for a one-off request such as a focus
     * trigger to start from, or null for a session that sends none.
     */
    @Nullable
    CaptureRequest.Builder newRepeatingRequestBuilder(@NonNull CameraDevice device)
            throws CameraAccessException {
        return null;
    }

    /**
     * Steadies the picture, when stabilization is on.
     *
     * <p>Preview stabilization is preferred wherever the camera has it: it steadies every stream
     * alike, a recording included, so what is recorded is what was shown. Video stabilization only
     * steadies what goes to an encoder, so it is only asked for by a session that feeds one. OIS is
     * the fallback where neither applies rather than an addition, since the platform recommends
     * against running optical and digital stabilization together.</p>
     *
     * <p>A still carries the same mode as the repeating request, because the mode is a session
     * parameter on many cameras and changing it for one capture would reconfigure the stream.</p>
     */
    void applyStabilization(@NonNull CaptureRequest.Builder builder) {
        // A photo mode leaves stabilization to the camera's own processing.
        if (mCamera2Module.isInPhotoMode()) {
            return;
        }
        CameraView.StabilizationMode picked = mCamera2Module.getStabilizationModePicked();
        // A lens without the mode picked applies the best it has, as stabilization turned on.
        if (picked != null && mCamera2Module.getSupportedStabilizationModes().contains(picked)) {
            applyStabilizationMode(builder, picked);
            return;
        }
        if (!mCamera2Module.isStabilizationEnabled()) {
            return;
        }
        CameraCharacteristics characteristics = mCamera2Module.getCameraCharacteristics();
        if (Build.VERSION.SDK_INT >= 33
                && Camera2Module.offersPreviewStabilization(characteristics)) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION);
        } else if (feedsAnEncoder() && Camera2Module.offersVideoStabilization(characteristics)) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        } else if (Camera2Module.offersOpticalStabilization(characteristics)) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }
    }

    /**
     * Applies one stabilization mode this camera has, picked over the best available. The digital
     * modes leave the lens to the camera, as CameraX does. The optical mode turns digital
     * stabilization off, as the platform recommends, and OFF turns the lens's off too. STANDARD
     * only steadies what goes to an encoder, so a session without one leaves it off.
     */
    private void applyStabilizationMode(@NonNull CaptureRequest.Builder builder,
            @NonNull CameraView.StabilizationMode mode) {
        switch (mode) {
            case PREVIEW:
                // Listed only from API 33; checked again for lint.
                if (Build.VERSION.SDK_INT >= 33) {
                    builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION);
                }
                break;
            case STANDARD:
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, feedsAnEncoder()
                        ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                break;
            case OPTICAL:
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
                break;
            default:
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
                break;
        }
    }

    /**
     * Applies the noise reduction and sharpening asked for, where either is not AUTO and this
     * camera lists it. Otherwise the request's template chooses.
     */
    void applyProcessing(@NonNull CaptureRequest.Builder builder) {
        CameraView.ProcessingLevel noiseReduction = mCamera2Module.getNoiseReduction();
        Integer noiseReductionMode = Camera2Module.processingMode(noiseReduction);
        if (noiseReductionMode != null
                && mCamera2Module.getSupportedNoiseReductions().contains(noiseReduction)) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, noiseReductionMode);
        }
        CameraView.ProcessingLevel sharpening = mCamera2Module.getSharpening();
        Integer edgeMode = Camera2Module.processingMode(sharpening);
        if (edgeMode != null && mCamera2Module.getSupportedSharpenings().contains(sharpening)) {
            builder.set(CaptureRequest.EDGE_MODE, edgeMode);
        }
    }

    /**
     * Asks for how far optical stabilisation moves the picture, with each frame, where the camera
     * can say and this session wants it: a recording keeps it beside the gyroscope, and a motion
     * stream hands it out.
     */
    void applyOisData(@NonNull CaptureRequest.Builder builder) {
        if (reportsLensShifts()) {
            builder.set(CaptureRequest.STATISTICS_OIS_DATA_MODE,
                    CaptureRequest.STATISTICS_OIS_DATA_MODE_ON);
        }
    }

    /**
     * Whether this session wants how far optical stabilisation moves the picture: while a
     * motion stream runs, and for a recording always.
     */
    boolean asksForOisData() {
        return mCamera2Module.streamsMotion();
    }

    /** Whether the camera is asked for its lens's shifts, and reports them, in this session. */
    private boolean reportsLensShifts() {
        return Build.VERSION.SDK_INT >= 28 && asksForOisData()
                && Camera2Module.offersOisData(mCamera2Module.getCameraCharacteristics());
    }

    /**
     * Whether this session fills a frame stream, whose frames each want what the camera said of
     * them for their lens calibration.
     */
    boolean feedsFrameStream() {
        return false;
    }

    /** Whether this session sends frames to an encoder, which video stabilization steadies. */
    boolean feedsAnEncoder() {
        return false;
    }

    private void applyFlash(@NonNull CaptureRequest.Builder builder) {
        if (!hasFlash()) {
            return;
        }
        switch (getFlash()) {
            case AUTO:
                // A few phones crash, or lose the picture, when the flash fires on its own; auto
                // flash there is plain auto-exposure, as CameraX makes it.
                builder.set(CaptureRequest.CONTROL_AE_MODE,
                        Camera2Quirks.disablesAutoFlash(mCamera2Module.getCameraCharacteristics())
                                ? CaptureRequest.CONTROL_AE_MODE_ON
                                : CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
                break;
            case ON:
                builder.set(CaptureRequest.CONTROL_AE_MODE,
                        CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
                break;
            case OFF:
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
                break;
        }
    }

    int getRelativeCameraOrientation() {
        return mCamera2Module.getRelativeCameraOrientation();
    }

    CameraView.OnImageCapturedListener getOnImageCapturedListener() {
        return mCamera2Module.getOnImageCapturedListener();
    }

    CameraView.OnVideoCapturedListener getOnVideoCapturedListener() {
        return mCamera2Module.getOnVideoCapturedListener();
    }

    @Override
    public void setMeteringRectangle(@Nullable MeteringRectangle meteringRectangle) {
        mMeteringRectangle = meteringRectangle;
    }

    @Nullable
    @Override
    public MeteringRectangle getMeteringRectangle() {
        return mMeteringRectangle;
    }

    /**
     * Applies zoom to a capture request.
     *
     * <p>Prefers CONTROL_ZOOM_RATIO, which is the only control that lets the camera switch
     * between the physical lenses behind a logical camera, so a ratio below one reaches an
     * ultra-wide and a high ratio reaches a telephoto. SCALER_CROP_REGION only ever crops the
     * sensor of the lens already in use, so it is the fallback for older devices.</p>
     */
    void applyZoom(@NonNull CaptureRequest.Builder builder) {
        applyZoom(builder, mCropRegion);
    }

    /** Applies zoom with a crop region already in the coordinates the request reads. */
    void applyZoom(@NonNull CaptureRequest.Builder builder, @Nullable Rect cropRegion) {
        if (Build.VERSION.SDK_INT >= 30 && mZoomRatio != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, mZoomRatio);
        } else if (cropRegion != null) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, cropRegion);
        }
    }

    /** See {@link Camera2Module#toMaximumResolution}. */
    @RequiresApi(31)
    @Nullable
    Rect toMaximumResolution(@Nullable Rect region) {
        return mCamera2Module.toMaximumResolution(region);
    }

    @Override
    public void setZoomRatio(@Nullable Float zoomRatio) {
        mZoomRatio = zoomRatio;
    }

    @Nullable
    @Override
    public Float getZoomRatio() {
        return mZoomRatio;
    }

    @Override
    public void setCropRegion(@Nullable Rect region) {
        mCropRegion = region;
    }

    /** The camera's own range, which only a photo mode's session narrows. */
    @Nullable
    @Override
    public Range<Float> getZoomRatioRange() {
        return null;
    }

    @Nullable
    @Override
    public Rect getCropRegion() {
        return mCropRegion;
    }

    @NonNull
    @Override
    public List<Surface> getSurfaces() {
        return new ArrayList<>();
    }

    @Override
    public void close() {}

    void showImageConfirmation(File file) {
        mCamera2Module.showImageConfirmation(file);
    }

    /** Shows a picture that wrote every one of {@code files}, reported as {@code file}. */
    void showImageConfirmation(@NonNull File file, @NonNull List<File> files) {
        mCamera2Module.showImageConfirmation(file, files);
    }

    void onImageFailed(@NonNull CameraError error) {
        mCamera2Module.onImageFailed(error);
    }

    void onShutter() {
        mCamera2Module.onShutter();
    }

    void onBurstShutter() {
        mCamera2Module.onBurstShutter();
    }

    void onVideoFailed(@NonNull CameraError error) {
        mCamera2Module.onVideoFailed(error);
    }

    static abstract class CameraSurface {
        final Camera2Module mCameraView;

        Size mSize;

        CameraSurface(Camera2Module cameraView) {
            mCameraView = cameraView;
        }

        Context getContext() {
            return mCameraView.getContext();
        }

        /** Where to tag a capture. Never waits for a fix. */
        @AnyThread
        @Nullable
        Location getLocation() {
            return mCameraView.getLocation();
        }

        CameraView.Quality getQuality() {
            return mCameraView.getQuality();
        }

        abstract void initialize(StreamConfigurationMap map);

        void initialize(Size size) {
            if (DEBUG) {
                Log.d(TAG, String.format("Initialized %s with width=%s and height=%s", getClass().getSimpleName(), size.getWidth(), size.getHeight()));
            }
            mSize = size;
        }

        void showImageConfirmation(File file) {
            mCameraView.showImageConfirmation(file);
        }

        void onImageFailed(@NonNull CameraError error) {
            mCameraView.onImageFailed(error);
        }

        void showVideoConfirmation(File file) {
            mCameraView.showVideoConfirmation(file);
        }

        void onVideoFailed(@NonNull CameraError error) {
            mCameraView.onVideoFailed(error);
        }

        /** Whether this surface has been given a size, and so can be asked for one. */
        boolean hasSize() {
            return mSize != null;
        }

        int getWidth() {
            return mSize.getWidth();
        }

        int getHeight() {
            return mSize.getHeight();
        }

        boolean isUsingFrontFacingCamera() {
            return mCameraView.isUsingFrontFacingCamera();
        }

        public boolean isMatchPreviewAspectRatioEnabled() {
            return mCameraView.isMatchPreviewAspectRatioEnabled();
        }

        String getCameraId() {
            try {
                return mCameraView.getActiveCamera();
            } catch (CameraAccessException e) {
                Log.e(TAG, "Failed to get camera id", e);

                // The default camera always has id 0
                return "0";
            }
        }

        abstract void close();

        abstract Surface getSurface();

        static class CompareSizesByArea implements Comparator<Size> {
            @Override
            public int compare(Size lhs, Size rhs) {
                // We cast here to ensure the multiplications won't overflow
                return Long.signum((long) lhs.getWidth() * lhs.getHeight() -
                        (long) rhs.getWidth() * rhs.getHeight());
            }
        }

        /**
         * How much resolution matching the preview's shape may cost. A real difference in shape
         * costs about a third at most, 4:3 against 16:9, so losing more than half means the view
         * was laid out oddly rather than shaped differently.
         */
        private static final double MIN_MATCHED_PIXEL_FRACTION = 0.5;

        /**
         * The best size of the shape the preview is, unless that costs too much resolution.
         *
         * @param matched the sizes of the preview's shape, which may be empty
         * @param all every size on offer, which is not
         * @return the size to record at
         */
        @VisibleForTesting
        static Size chooseLargestMatching(
                @NonNull List<Size> matched, @NonNull List<Size> all,
                @NonNull Comparator<Size> comparator) {
            Size best = Collections.max(all, comparator);
            if (matched.isEmpty()) {
                return best;
            }
            Size bestMatching = Collections.max(matched, comparator);
            long matchedPixels = (long) bestMatching.getWidth() * bestMatching.getHeight();
            long bestPixels = (long) best.getWidth() * best.getHeight();
            if (matchedPixels < bestPixels * MIN_MATCHED_PIXEL_FRACTION) {
                Log.w(TAG, "Ignoring the preview's aspect ratio: it would record "
                        + bestMatching + " where " + best + " is available");
                return best;
            }
            return bestMatching;
        }

        Size chooseSize(List<Size> choices, Size recommendedSize) {
            return chooseSize(choices, recommendedSize, getQuality());
        }

        /** The size of the choices to stream at for a quality, as {@link #chooseSize} chooses. */
        Size chooseSize(List<Size> choices, Size recommendedSize,
                @NonNull CameraView.Quality quality) {
            if (choices == null || choices.isEmpty()) {
                Log.e(TAG, "No available sizes to choose from");
                throw new IllegalStateException("No available sizes to choose from");
            }
            if (DEBUG) {
                Log.d(TAG, "Choosing from sizes " + choices);
            }
            Comparator<Size> comparator = new CompareSizesByArea();
            List<Size> availableSizes;
            // The shape to take: the ratio asked for, which is kept to whatever it costs, or the
            // preview's where that is matched, unless it costs too much.
            float ratio = mCameraView.outputRatio();
            boolean strict = ratio > 0;
            Size shape = strict ? new Size(Math.round(ratio * 1000), 1000)
                    : mCameraView.matchesViewShape() ? recommendedSize : null;
            switch (quality) {
                case LOW:
                    if (shape != null) {
                        availableSizes = getSizes(choices, CameraView.Quality.LOW, shape);
                        if (!availableSizes.isEmpty()) {
                            return strict ? Collections.max(availableSizes, comparator)
                                    : chooseLargestMatching(availableSizes,
                                    getSizes(choices, CameraView.Quality.LOW), comparator);
                        }
                        if (DEBUG)
                            Log.e(TAG, "Couldn't find a low quality size with the same aspect ratio as the preview");
                    }
                    availableSizes = getSizes(choices, CameraView.Quality.LOW);
                    if (!availableSizes.isEmpty()) {
                        return Collections.max(availableSizes, comparator);
                    }
                    if (DEBUG) Log.e(TAG, "Couldn't find a low quality size");
                    // Fall-through
                case MEDIUM:
                    if (shape != null) {
                        availableSizes = getSizes(choices, CameraView.Quality.MEDIUM, shape);
                        if (!availableSizes.isEmpty()) {
                            return strict ? Collections.max(availableSizes, comparator)
                                    : chooseLargestMatching(availableSizes,
                                    getSizes(choices, CameraView.Quality.MEDIUM), comparator);
                        }
                        if (DEBUG)
                            Log.e(TAG, "Couldn't find a medium quality size with the same aspect ratio as the preview");
                    }
                    availableSizes = getSizes(choices, CameraView.Quality.MEDIUM);
                    if (!availableSizes.isEmpty()) {
                        return Collections.max(availableSizes, comparator);
                    }
                    if (DEBUG) Log.e(TAG, "Couldn't find a medium quality size");
                    // Fall-through
                case HIGH:
                    if (shape != null) {
                        availableSizes = getSizes(choices, CameraView.Quality.HIGH, shape);
                        if (!availableSizes.isEmpty()) {
                            return strict ? Collections.max(availableSizes, comparator)
                                    : chooseLargestMatching(availableSizes,
                                    getSizes(choices, CameraView.Quality.HIGH), comparator);
                        }
                        if (DEBUG)
                            Log.e(TAG, "Couldn't find a high quality size with the same aspect ratio as the preview");
                    }
                    availableSizes = getSizes(choices, CameraView.Quality.HIGH);
                    if (!availableSizes.isEmpty()) {
                        return Collections.max(availableSizes, comparator);
                    }
                    if (DEBUG) Log.e(TAG, "Couldn't find a high quality size");
                    // Fall-through
                case MAX:
                    if (shape != null) {
                        availableSizes = getSizes(choices, CameraView.Quality.MAX, shape);
                        if (!availableSizes.isEmpty()) {
                            return strict ? Collections.max(availableSizes, comparator)
                                    : chooseLargestMatching(availableSizes,
                                    getSizes(choices, CameraView.Quality.MAX), comparator);
                        }
                        if (DEBUG)
                            Log.e(TAG, "Couldn't find a max quality size with the same aspect ratio as the preview");
                    }
                    availableSizes = getSizes(choices, CameraView.Quality.MAX);
                    if (!availableSizes.isEmpty()) {
                        return Collections.max(availableSizes, comparator);
                    }
                    if (DEBUG) Log.e(TAG, "Couldn't find a max quality size");
                    return Collections.max(choices, comparator);
                default:
                    Log.e(TAG, "Couldn't find a suitable size, returning max possible size");
                    return Collections.max(choices, comparator);
            }
        }

        static List<Size> getSizes(List<Size> choices, CameraView.Quality quality) {
            return getSizes(choices, quality, null);
        }

        static List<Size> getSizes(List<Size> choices, CameraView.Quality quality, @Nullable Size recommendedSize) {
            List<Size> availableSizes = new ArrayList<>(choices.size());
            for (Size size : choices) {
                if (quality == CameraView.Quality.HIGH
                        && (size.getWidth() > SIZE_1080P.getWidth()
                        || size.getHeight() > SIZE_1080P.getHeight())) {
                    continue;
                }
                if (quality == CameraView.Quality.MEDIUM
                        && (size.getWidth() > SIZE_720P.getWidth()
                        || size.getHeight() > SIZE_720P.getHeight())) {
                    continue;
                }
                if (quality == CameraView.Quality.LOW
                        && (size.getWidth() > SIZE_480P.getWidth()
                        || size.getHeight() > SIZE_480P.getHeight())) {
                    continue;
                }

                if (recommendedSize == null) {
                    availableSizes.add(size);
                } else if (sameAspectRatio(size, recommendedSize)) {
                    // Only look at sizes that match the aspect ratio of the preview, because that's what
                    // the user sees when they take the picture.
                    availableSizes.add(size);
                }
            }
            if (DEBUG) {
                Log.d(TAG, "Filtered the choices down to: " + availableSizes);
            }
            return availableSizes;
        }

        static boolean sameAspectRatio(Size a, Size b) {
            return Math.abs((float) a.getWidth() / a.getHeight() - (float) b.getWidth() / b.getHeight()) < 0.01f;
        }

        static List<Size> filter(Size[] sizes) {
            return filter(sizes, Camera2Module.MAX_SUPPORTED_SIZE);
        }

        static List<Size> filter(Size[] sizes, Size maxSize) {
            List<Size> availableSizes = new ArrayList<>(sizes.length);
            for (Size size : sizes) {
                if (size.getWidth() > maxSize.getWidth()
                        || size.getHeight() > maxSize.getHeight()) {
                    continue;
                }
                availableSizes.add(size);
            }
            return availableSizes;
        }

        /** Whether a size fits within a bound, as {@link #filter} keeps it; any does, with none. */
        static boolean fits(@NonNull Size size, @Nullable Size maxSize) {
            return maxSize == null || (size.getWidth() <= maxSize.getWidth()
                    && size.getHeight() <= maxSize.getHeight());
        }

        static <T> T[] concat(T[] first, T[] second) {
            T[] result = Arrays.copyOf(first, first.length + second.length);
            System.arraycopy(second, 0, result, first.length, second.length);
            return result;
        }
    }
}
