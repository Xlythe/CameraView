package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.stream.VideoRecorder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.xlythe.view.camera.ICameraModule.DEBUG;
import static com.xlythe.view.camera.ICameraModule.TAG;

/**
 * The preview with a caller's stream beside it - frames for analysis, or an encoder for a live
 * stream - and a still output, so a picture can be taken while either runs.
 *
 * <p>The still is the same picture a {@link PictureSession} takes, less what a camera promises
 * only beside a preview alone: RAW, Ultra HDR and an unbinned readout, which also stalls the
 * frames the stream is waiting on. A camera that will not configure the three outputs together
 * gets this session again without the still, which is how it was before a stream could have
 * one.</p>
 */
@RequiresApi(21)
class StreamSession extends PictureSession {

    /** The caller's stream, sized once the preview has a size. */
    private final StreamSurface mStreamSurface;

    /** Whether this session carries a still output beside the stream. */
    private final boolean mWithStill;

    StreamSession(Camera2Module camera2Module, VideoRecorder.SurfaceProvider surfaceProvider,
            boolean withStill) {
        super(camera2Module);
        mStreamSurface = new StreamSurface(camera2Module, surfaceProvider, getPreviewSurface());
        mWithStill = withStill;
    }

    public VideoRecorder.SurfaceProvider getSurfaceProvider() {
        return mStreamSurface.mSurfaceProvider;
    }

    @Override
    boolean feedsFrameStream() {
        return getSurfaceProvider() instanceof FrameStream.FrameSurfaceProvider;
    }

    /** A stream's encoder takes 8-bit frames, so the preview beside it stays 8-bit too. */
    @Override
    protected boolean framesHdr() {
        return false;
    }

    @Override
    protected void onPreviewInitialized(@NonNull StreamConfigurationMap map) {
        mStreamSurface.initialize(map);
    }

    @Override
    protected boolean hasStillCapture() {
        // Beside another camera the stream is the one output there is room for.
        return mWithStill && !getModule().isBesideOtherCameras();
    }

    @Override
    protected boolean allowsUltraHdr() {
        return false;
    }

    @Override
    protected boolean allowsRaw() {
        return false;
    }

    @Override
    protected boolean allowsMaximumResolution() {
        return false;
    }

    /** The stream's encoder holds the slot a motion photo's would take. */
    @Override
    protected boolean allowsMotionPhoto() {
        return false;
    }

    /** The camera writes the stream straight into its 8-bit encoder, so it streams SDR. */
    @Override
    protected boolean allowsHlgIntoEffect() {
        return false;
    }

    /**
     * A still is taken as the moment stands, as a recording's snapshot is: the stream's
     * repeating request runs without the flash strategy a pre-flash would be metered against.
     */
    @Override
    protected boolean metersForFlash() {
        return false;
    }

    /**
     * Whether the stream is frames for analysis, such as frame analysis's, subject tracking's or
     * detections', rather than an encoder's.
     */
    private boolean carriesFrames() {
        return mStreamSurface.mSurfaceProvider instanceof FrameStream.FrameSurfaceProvider;
    }

    private CaptureRequest createCaptureRequest(@NonNull CameraDevice device) throws CameraAccessException {
        return newRepeatingRequestBuilder(device).build();
    }

    @NonNull
    @Override
    CaptureRequest.Builder newRepeatingRequestBuilder(@NonNull CameraDevice device)
            throws CameraAccessException {
        // Frames for analysis repeat as the preview alone would, and only an encoder's stream
        // takes the record template. Beside the record template a camera may take its pictures
        // as video snapshots rather than from the frames it already holds: a Pixel 6 Pro took
        // them 120 ms later, which frames for analysis have no reason to cost.
        CaptureRequest.Builder builder;
        if (carriesFrames()) {
            builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW);
        } else {
            builder = newRecordingRequestBuilder(device, true /* namesRecordIntent */);
        }
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        applyAeMode(builder, false /* withFlashStrategy */);
        applyAeTargetFpsRange(builder);
        applyManualExposure(builder, THIRTIETH_NANOS);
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
        builder.addTarget(getPreviewSurface().getSurface());
        builder.addTarget(mStreamSurface.getSurface());
        return builder;
    }

    @Override
    boolean feedsAnEncoder() {
        return !carriesFrames();
    }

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
        surfaces.add(mStreamSurface.getSurface());
        return surfaces;
    }

    @Override
    public void close() {
        super.close();
        mStreamSurface.close();
    }

    /**
     * A caller's stream as a camera output, sized from the preview or within the cap the stream
     * asks for. A recording carries one too, for a stream attached before it started.
     */
    static final class StreamSurface extends CameraSurface {
        /** Whose stream it is, asked for the surface to fill. */
        final VideoRecorder.SurfaceProvider mSurfaceProvider;
        /** The preview, whose size the stream takes when it sets no cap. */
        private final CameraSurface mPreviewSurface;
        /** What the stream handed over for this session, or null before it is asked. */
        @Nullable private Surface mSurface;
        /** The size the stream was asked for {@link #mSurface} at. */
        @Nullable private Size mAskedSize;

        StreamSurface(Camera2Module camera2Module, VideoRecorder.SurfaceProvider surfaceProvider, CameraSurface previewSurface) {
            super(camera2Module);
            mSurfaceProvider = surfaceProvider;
            mPreviewSurface = previewSurface;
        }

        @Override
        void initialize(StreamConfigurationMap map) {
            if (DEBUG) Log.d(TAG, "Initializing StreamSession");

            Size maxSize = mSurfaceProvider.getMaxSize();
            if (maxSize == null) {
                super.initialize(mPreviewSurface.mSize);
                return;
            }

            // The caller is sending this somewhere the preview resolution will not fit. Take the
            // largest size the camera can feed MediaCodec within the bound, since an arbitrary
            // size is not guaranteed to configure.
            Size[] supported = mCameraView.outputSizes(Camera2Quirks.Output.PRIVATE,
                    map.getOutputSizes(MediaCodec.class));
            Size verified = mCameraView.verifiedSize(Camera2Quirks.Output.PRIVATE);
            if (verified != null && fits(verified, maxSize)) {
                // The size CameraX tested on a phone whose outputs are cropped at others.
                super.initialize(verified);
                return;
            }
            List<Size> candidates = filter(supported, maxSize);
            if (!candidates.isEmpty()) {
                // The preview's shape where the camera offers it, as CameraX picks: a camera crops
                // each stream to its own shape, so a frame of another shape shows another view.
                List<Size> previewShaped = sameShape(candidates, mPreviewSurface.mSize);
                super.initialize(Collections.max(
                        previewShaped.isEmpty() ? candidates : previewShaped,
                        new CompareSizesByArea()));
                return;
            }

            // Nothing fits. The cap is there because of a bandwidth ceiling, so overshoot it by as
            // little as possible rather than falling back to the preview, which is larger still.
            if (supported.length > 0) {
                Size smallest = Collections.min(Arrays.asList(supported), new CompareSizesByArea());
                Log.w(TAG, "No stream size within " + maxSize + ", using " + smallest);
                super.initialize(smallest);
                return;
            }
            Log.w(TAG, "Camera reports no MediaCodec sizes, falling back to the preview");
            super.initialize(mPreviewSurface.mSize);
        }

        /** The sizes the shape of the given one, to within a percent, or none if it is null. */
        @NonNull
        private static List<Size> sameShape(@NonNull List<Size> sizes, @Nullable Size shape) {
            List<Size> same = new ArrayList<>();
            if (shape == null) {
                return same;
            }
            for (Size size : sizes) {
                long across = (long) size.getWidth() * shape.getHeight();
                long down = (long) shape.getWidth() * size.getHeight();
                if (Math.abs(across - down) * 100 <= down) {
                    same.add(size);
                }
            }
            return same;
        }

        /**
         * The surface for this session, asked for once: the stream takes another ask as a camera
         * starting afresh, perhaps on another lens, and sends a key frame for it. Asked again only
         * if the size changes.
         */
        @Override
        synchronized Surface getSurface() {
            if (mSurface == null || !mSize.equals(mAskedSize)) {
                mSurface = mSurfaceProvider.getSurface(getWidth(), getHeight(),
                        mCameraView.getSensorOrientation(), mCameraView.isUsingFrontFacingCamera());
                mAskedSize = mSize;
            }
            return mSurface;
        }

        @Override
        void close() {
            // The Surface belongs to the VideoRecorder that handed it over, and the preview
            // Surface belongs to PreviewSession, which closes it from super.close(). Closing
            // the preview from here only closed it a second time and never released this one.
        }
    }
}
