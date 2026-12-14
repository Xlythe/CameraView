package com.xlythe.view.camera.v2;

import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.HdrStreams;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.GlMath;
import com.xlythe.view.camera.gl.HdrEglSurface;

import androidx.annotation.CallSuper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import static com.xlythe.view.camera.ICameraModule.DEBUG;
import static com.xlythe.view.camera.ICameraModule.TAG;

@RequiresApi(21)
class PreviewSession extends SessionImpl {
    /**
     * The preview must always be limited to, at most, 1080p. Without that limit, max-resolution
     * pictures will break and high-resolution pictures will crash on the Nexus 5X (due to a lack
     * of CTS tests for this combination).
     */
    private final PreviewSurface mPreviewSurface;

    PreviewSession(Camera2Module camera2Module) {
        super(camera2Module);
        mPreviewSurface = new PreviewSurface(camera2Module);
    }

    CameraSurface getPreviewSurface() {
        return mPreviewSurface;
    }

    /**
     * Holds the preview to one size instead of choosing one for the view, for a constrained
     * high-speed session, which takes every surface at the size published for it.
     */
    void requirePreviewSize(@NonNull Size size) {
        mPreviewSurface.mRequiredSize = size;
    }

    @Override
    public void initialize(@NonNull StreamConfigurationMap map) throws CameraAccessException {
        mPreviewSurface.initialize(map, recordsHdr(), framesHdr(), allowsHlgIntoEffect());
        transformPreview(mPreviewSurface.getWidth(), mPreviewSurface.getHeight());
    }

    @Override
    public void onLayoutChanged() throws CameraAccessException {
        transformPreview(mPreviewSurface.getWidth(), mPreviewSurface.getHeight());
    }

    @Override
    public long getDynamicRangeProfile(@NonNull Surface surface) {
        return surface == mPreviewSurface.getSurface()
                ? mPreviewSurface.getDynamicRangeProfile() : super.getDynamicRangeProfile(surface);
    }

    /**
     * Whether the session records in HDR, which the preview then streams in too, shown as HDR
     * where the display can and tone-mapped where it cannot.
     */
    protected boolean recordsHdr() {
        return false;
    }

    /**
     * Whether what this session captures is HDR, so that the preview is worth showing in HDR on a
     * display that can: an HDR recording is being framed, or an Ultra HDR picture.
     */
    protected boolean framesHdr() {
        return getModule().recordsHdr();
    }

    /**
     * Whether the camera may stream HLG into an effect in this session. Not where the session
     * has an output of its own that the camera writes to directly and that has to stay SDR: a
     * camera may write HLG into every output in a session with an HLG stream whose format it
     * chooses, as the Galaxy S25 Ultra does, and nothing draws those back to SDR.
     */
    protected boolean allowsHlgIntoEffect() {
        return true;
    }

    private CaptureRequest createCaptureRequest(@NonNull CameraDevice device) throws CameraAccessException {
        return newPreviewRequest(device).build();
    }

    @NonNull
    @Override
    CaptureRequest.Builder newRepeatingRequestBuilder(@NonNull CameraDevice device)
            throws CameraAccessException {
        return newPreviewRequest(device);
    }

    /** The preview's request, which a one-off request such as a metering trigger starts from. */
    @NonNull
    CaptureRequest.Builder newPreviewRequest(@NonNull CameraDevice device)
            throws CameraAccessException {
        CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        applyAeMode(builder, true /* withFlashStrategy */);
        applyAeTargetFpsRange(builder);
        applyManualExposure(builder, PREVIEW_FRAME_NANOS);
        applyExposureCompensation(builder);
        applyManualFocus(builder);
        applyWhiteBalance(builder);
        applyExposureLock(builder);
        applyRegions(builder);
        applyZoom(builder);
        applyStabilization(builder);
        applyProcessing(builder);
        applyFaceDetection(builder);
        applyOisData(builder);
        builder.addTarget(mPreviewSurface.getSurface());
        addRepeatingTargets(builder);
        return builder;
    }

    /**
     * Lets a subclass send the preview's frames to its own outputs as well, for an output that
     * wants every frame the preview gets rather than one capture at a time.
     */
    protected void addRepeatingTargets(@NonNull CaptureRequest.Builder builder) {}

    @Override
    public void onAvailable(@NonNull CameraDevice device, @NonNull CameraCaptureSession session) throws CameraAccessException {
        session.setRepeatingRequest(createCaptureRequest(device), repeatingCallback(), getHandler());
    }

    @Override
    public void onInvalidate(@NonNull CameraDevice device, @NonNull CameraCaptureSession session) throws CameraAccessException {
        session.setRepeatingRequest(createCaptureRequest(device), repeatingCallback(), getHandler());
    }

    @NonNull
    @Override
    public List<Surface> getSurfaces() {
        List<Surface> surfaces = super.getSurfaces();
        surfaces.add(mPreviewSurface.getSurface());
        return surfaces;
    }

    @CallSuper
    @Override
    public void close() {
        super.close();
        mPreviewSurface.close();
    }

    private static final class PreviewSurface extends CameraSurface {
        private Size chooseOptimalSize(List<Size> choices, int viewWidth, int viewHeight) {
            if (DEBUG) {
                Log.d(TAG, "Choosing from sizes " + choices);
            }
            if (choices.isEmpty()) {
                throw new IllegalStateException("Camera reports no preview sizes");
            }

            // These sizes are all larger than our view port, so we won't have to scale the image up.
            List<Size> availableSizes = new ArrayList<>(choices.size());
            for (Size size : choices) {
                if (size.getWidth() >= viewWidth && size.getHeight() >= viewHeight) {
                    availableSizes.add(size);
                }
            }

            if (DEBUG) {
                Log.d(TAG, "Filtered the choices down to: " + availableSizes);
            }

            if (availableSizes.isEmpty()) {
                Log.e(TAG, "Couldn't find a suitable size");
                availableSizes.add(Collections.max(choices, new CompareSizesByArea()));
            }

            return Collections.min(availableSizes, new CompareSizesByArea());
        }

        private List<Size> getSizes(StreamConfigurationMap map) {
            Size[] supported = mCameraView.outputSizes(Camera2Quirks.Output.PRIVATE,
                    map.getOutputSizes(SurfaceTexture.class));
            return filter(supported, mCameraView.getPreviewSizeCap(Arrays.asList(supported)));
        }

        /**
         * The size the preview takes: the one it is required to be, or on a phone whose outputs
         * are cropped at other sizes the one CameraX tested there, or else the best for the view.
         */
        private Size chooseSize(StreamConfigurationMap map) {
            if (mRequiredSize != null) {
                return mRequiredSize;
            }
            Size verified = mCameraView.verifiedSize(Camera2Quirks.Output.PRIVATE);
            if (verified != null) {
                return verified;
            }
            // In the frame's orientation: a portrait view on a landscape sensor otherwise asks
            // for a stream taller than the sensor's, and on some phones the size that stands in
            // is a cropped one, showing less than the camera's frames do.
            Size view = mCameraView.viewSizeInFrame();
            List<Size> choices = getSizes(map);
            // The emulator's back camera crops its 16:9 sizes off centre from its 4:3 ones, so a
            // 4:3 preview shows a different part of the scene than a 16:9 recording of the view's
            // shape does. A 16:9 preview there shows what the recording holds.
            if (mCameraView.matchesViewShape() && !mCameraView.isUsingFrontFacingCamera()
                    && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))) {
                List<Size> wide = new ArrayList<>();
                for (Size size : choices) {
                    if (size.getWidth() * 9 == size.getHeight() * 16) wide.add(size);
                }
                if (!wide.isEmpty()) choices = wide;
            }
            return chooseOptimalSize(choices, view.getWidth(), view.getHeight());
        }

        private Surface mSurface;

        /** Whether the camera is writing into the renderer rather than into the view. */
        private boolean mThroughGl;

        /** The one size this preview may be, or null to choose one for the view. */
        @Nullable
        private Size mRequiredSize;

        /** The dynamic range profile the camera streams the preview in. */
        private long mProfile = Camera2Module.STANDARD_PROFILE;

        /**
         * The preview's hold on the window's HDR colour mode while it streams HDR, or null while
         * it streams SDR.
         */
        @Nullable
        private HdrStreams.Hold mHold;

        PreviewSurface(Camera2Module cameraView) {
            super(cameraView);
        }

        @Override
        void initialize(StreamConfigurationMap map) {
            initialize(map, false, false, false);
        }

        /**
         * @param recordsHdr whether the session records in HDR, which the preview then streams in
         * @param framesHdr whether the session captures HDR, which makes the preview worth showing
         *     in HDR where the display can
         * @param hlgIntoEffect whether the camera may stream HLG into an effect, which it then does
         *     where the effect and the camera can
         */
        void initialize(StreamConfigurationMap map, boolean recordsHdr, boolean framesHdr,
                boolean hlgIntoEffect) {
            if (DEBUG) Log.d(TAG, "Initializing PreviewSession");
            super.initialize(chooseSize(map));

            SurfaceTexture texture = mCameraView.getSurfaceTexture();
            if (texture == null) {
                // This will be caught in Camera2Module.setSession
                throw new IllegalStateException(
                        "Expected a SurfaceTexture to exist, but none does. "
                            + "Was the SurfaceTexture already closed?");
            }
            mCameraView.sizePreviewBuffer(this, texture, getWidth(), getHeight());

            FrameRenderThread effect = mCameraView.getEffect();
            if (effect != null) {
                // HLG into the effect where it can draw it for an HDR output: the view, which is
                // then an HLG window held in HDR like the camera's own HDR preview, or the
                // recording. Every other output is tone-mapped by the effect.
                long profile = Build.VERSION.SDK_INT >= 33 && hlgIntoEffect
                        ? mCameraView.effectInputProfile(recordsHdr)
                        : Camera2Module.STANDARD_PROFILE;
                boolean hlgWindow = profile != Camera2Module.STANDARD_PROFILE
                        && mCameraView.showsHdrPreview();
                mThroughGl = initializeThroughGl(effect, texture, hlgWindow);
                if (mThroughGl) {
                    mProfile = profile;
                    if (hlgWindow) {
                        mHold = mCameraView.hdrStreams().hold();
                    }
                    return;
                }
                // The renderer came up and then would not give us a texture, which leaves the
                // camera with nowhere to write. Straight to the preview is better than nothing.
                Log.w(TAG, "The renderer has no input, so this preview goes round it");
            }

            if (Build.VERSION.SDK_INT >= 33) {
                mProfile = chooseProfile(recordsHdr, framesHdr);
                if (mProfile != Camera2Module.STANDARD_PROFILE) {
                    // Shown as HDR where the display can, and tone-mapped where it cannot.
                    mHold = mCameraView.hdrStreams().hold();
                }
            }

            // This is the output Surface we need to start the preview.
            mSurface = new Surface(texture);
        }

        /**
         * The profile to stream the preview in: the recording's while the session records HDR,
         * HDR where HDR is captured and the display shows it, and otherwise 8-bit.
         */
        @RequiresApi(33)
        private long chooseProfile(boolean recordsHdr, boolean framesHdr) {
            long hdr = Camera2Module.hdrProfile(mCameraView.getCameraCharacteristics());
            if (hdr == Camera2Module.STANDARD_PROFILE) {
                return hdr;
            }
            if (recordsHdr) {
                return hdr;
            }
            if (!framesHdr || !mCameraView.showsHdrPreview()) {
                return Camera2Module.STANDARD_PROFILE;
            }
            int stillFormat = mCameraView.getPictureFormat() == CameraView.PictureFormat.ULTRA_HDR
                    ? ImageFormat.JPEG_R
                    : mCameraView.writesOwnHeic() ? ImageFormat.HEIC : ImageFormat.JPEG;
            if (!mCameraView.supportsHdrPreview(new Size(getWidth(), getHeight()), stillFormat)) {
                Log.d(TAG, "This camera cannot stream an HDR preview beside its still");
                return Camera2Module.STANDARD_PROFILE;
            }
            return hdr;
        }

        /** The profile the preview streams in. */
        long getDynamicRangeProfile() {
            return mProfile;
        }

        /**
         * Points the camera at the renderer, and the renderer at the view.
         *
         * <p>The same size for both, and the frame drawn with the transform the camera itself
         * reports - which is what the preview would have been given had it come straight from
         * the camera. So the view transform that was already orienting the preview still does,
         * and going through GL changes nothing about where the picture sits.</p>
         *
         * @return whether the camera has somewhere to write
         */
        private boolean initializeThroughGl(@NonNull FrameRenderThread effect,
                @NonNull SurfaceTexture preview, boolean hlgWindow) {
            SurfaceTexture input = effect.getInputSurfaceTexture();
            if (input == null) {
                return false;
            }
            Size size = new Size(getWidth(), getHeight());
            effect.setInputBufferSize(size);
            mSurface = new Surface(input);
            effect.addOutput(this, new Surface(preview), size, size,
                    GlMath.ScaleType.FILL_CENTER,
                    (surfaceTextureMatrix, into) ->
                            System.arraycopy(surfaceTextureMatrix, 0, into, 0, into.length),
                    hlgWindow ? HdrEglSurface.HLG : HdrEglSurface.NONE);
            return true;
        }

        @Override
        Surface getSurface() {
            return mSurface;
        }

        @Override
        void close() {
            if (mThroughGl) {
                FrameRenderThread effect = mCameraView.getEffect();
                if (effect != null) {
                    // Before the surface goes, because it is being drawn into, and removing an
                    // output releases the one it was drawing into.
                    effect.removeOutput(this);
                }
                mThroughGl = false;
            }
            if (mSurface != null) {
                mSurface.release();
                mSurface = null;
            }
            if (mHold != null) {
                mHold.release();
                mHold = null;
            }
            mCameraView.forgetPreviewBufferSize(this);
            mProfile = Camera2Module.STANDARD_PROFILE;
        }
    }
}
