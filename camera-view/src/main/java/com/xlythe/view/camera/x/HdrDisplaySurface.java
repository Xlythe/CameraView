package com.xlythe.view.camera.x;

import static com.xlythe.view.camera.ICameraModule.DEBUG;
import static com.xlythe.view.camera.ICameraModule.TAG;

import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.DynamicRange;
import androidx.camera.core.SurfaceRequest;

import com.xlythe.view.camera.HdrSurface;
import com.xlythe.view.camera.gl.HdrEglSurface;

import java.util.concurrent.Executor;

/**
 * Puts one HDR display stream on the HDR preview surface, from asking for the surface to giving
 * it up once the camera is done with it.
 */
final class HdrDisplaySurface implements HdrSurface.Listener {
    /** The module the stream belongs to, which says whether it still wants the stream. */
    interface Host {
        /** Whether a bind is still the current one, with the camera open. */
        @MainThread
        boolean isCurrent(long generation);

        /** The lease the display stream holds now, or null while it is on the TextureView. */
        @MainThread
        @Nullable
        HdrSurface.Lease getHdrLease();

        /** Records the lease the display stream holds, or null while it holds none. */
        @MainThread
        void setHdrLease(@Nullable HdrSurface.Lease lease);

        /** Sends a bind's display stream to the TextureView from now on. */
        @MainThread
        void refuseHdr(long generation);

        /** Positions the stream, now that CameraX has said how it is cropped and turned. */
        @MainThread
        void onTransformationInfo(@NonNull Size resolution,
                @NonNull SurfaceRequest.TransformationInfo information);
    }

    /** Says whether the stream is still wanted, and positions it. */
    private final Host mHost;
    /** The surface the stream is shown on. */
    private final HdrSurface mHdrSurface;
    /** Runs CameraX's callbacks on the main thread. */
    private final Executor mMainExecutor;
    /** The bind the stream belongs to. */
    private final long mStreamGeneration;
    /** CameraX's request for the stream's surface. */
    private final SurfaceRequest mRequest;
    /** The claim on the HDR surface, held until the camera has finished with it. */
    @Nullable private HdrSurface.Lease mLease;
    /** Whether the surface has been handed to CameraX, which then says when it is done. */
    private boolean mProvided;

    HdrDisplaySurface(@NonNull Host host, @NonNull HdrSurface hdrSurface,
            @NonNull Executor mainExecutor, long generation, @NonNull SurfaceRequest request) {
        mHost = host;
        mHdrSurface = hdrSurface;
        mMainExecutor = mainExecutor;
        mStreamGeneration = generation;
        mRequest = request;
    }

    /** Whether a stream carries 10-bit HLG or PQ, which the HDR surface shows as HDR. */
    static boolean isTenBitHdr(@NonNull DynamicRange range) {
        int encoding = range.getEncoding();
        return range.getBitDepth() == DynamicRange.BIT_DEPTH_10_BIT
                && encoding != DynamicRange.ENCODING_SDR
                && encoding != DynamicRange.ENCODING_UNSPECIFIED
                && encoding != DynamicRange.ENCODING_HDR_UNSPECIFIED;
    }

    /**
     * Whether a display stream goes on the HDR surface: a 10-bit HLG or PQ stream, from a bind
     * whose HDR stream has not been refused, on a display that shows HDR.
     */
    @MainThread
    static boolean accepts(@NonNull SurfaceRequest request, boolean refused,
            @NonNull HdrSurface hdrSurface) {
        DynamicRange range = request.getDynamicRange();
        return !refused && isTenBitHdr(range) && hdrSurface.isAvailable(colorSpaceOf(range));
    }

    /**
     * The colour space a stream's frames are in: HLG, PQ for HDR10 and HDR10+, or none for one
     * the HDR surface can only show untouched, such as Dolby Vision.
     */
    @HdrEglSurface.ColorSpace
    static int colorSpaceOf(@NonNull DynamicRange range) {
        switch (range.getEncoding()) {
            case DynamicRange.ENCODING_HLG:
                return HdrEglSurface.HLG;
            case DynamicRange.ENCODING_HDR10:
            case DynamicRange.ENCODING_HDR10_PLUS:
                return HdrEglSurface.PQ;
            default:
                return HdrEglSurface.NONE;
        }
    }

    @MainThread
    void provide() {
        Size resolution = mRequest.getResolution();
        HdrSurface.Lease lease = mHdrSurface.acquire(resolution.getWidth(),
                resolution.getHeight(), colorSpaceOf(mRequest.getDynamicRange()), this);
        mLease = lease;
        mHost.setHdrLease(lease);
        mRequest.addRequestCancellationListener(mMainExecutor, lease::release);
        mRequest.setTransformationInfoListener(mMainExecutor, information -> {
            if (!mHost.isCurrent(mStreamGeneration) || mHost.getHdrLease() != lease) return;
            if (!information.hasCameraTransform()) {
                // CameraX copied the stream through its own pipeline, so nothing turns it
                // upright on the way to the display, and a SurfaceView cannot be turned.
                Log.w(TAG, "Showing the HDR preview as SDR, because it arrived unrotated");
                mHost.refuseHdr(mStreamGeneration);
                mHost.setHdrLease(null);
                if (!mProvided) lease.release();
                mRequest.invalidate();
                return;
            }
            mHost.onTransformationInfo(resolution, information);
        });
    }

    @MainThread
    @Override
    public void onSurfaceReady(@NonNull Surface surface) {
        HdrSurface.Lease lease = mLease;
        if (lease == null) return;
        if (!mHost.isCurrent(mStreamGeneration) || mHost.getHdrLease() != lease) {
            lease.release();
            mRequest.willNotProvideSurface();
            return;
        }
        mProvided = true;
        mRequest.provideSurface(surface, mMainExecutor, result -> {
            mRequest.clearTransformationInfoListener();
            lease.release();
            if (DEBUG) Log.d(TAG, "HDR display surface released with result "
                    + result.getResultCode());
        });
    }

    @MainThread
    @Override
    public void onSurfaceLost() {
        // Asks CameraX for a new request, which is given the surface once it exists again.
        mRequest.invalidate();
    }
}
