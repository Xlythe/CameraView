package com.xlythe.view.camera;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

import java.util.Locale;

/**
 * One of the physical lenses behind a camera, such as its ultra-wide or its telephoto, for
 * {@link CameraView#setLens}. {@link CameraView#getLenses} lists the open camera's.
 *
 * <p>Parcelable, so a lens picked can be saved with an app's state and handed back after a
 * restore. It names its camera and lens by id, so it means the same lens on the same phone.</p>
 */
public final class CameraLens implements Parcelable {
    /** The 35 mm frame's diagonal, which a 35 mm-equivalent focal length is measured against. */
    private static final float FULL_FRAME_DIAGONAL_MM = 43.27f;

    /** The camera whose lens this is, as CameraManager names it. */
    @NonNull private final String mCameraId;
    /** This lens's own camera id, one of the physical ids behind {@link #mCameraId}. */
    @NonNull private final String mPhysicalCameraId;
    /** Where this lens sits on its camera's zoom range, as its ZoomPreset's ratio does. */
    private final float mZoomRatio;
    /** The lens's focal length in millimetres. */
    private final float mFocalLength;
    /** The focal length a 35 mm camera would need for the same field of view, rounded. */
    private final int mEquivalentFocalLength;

    private CameraLens(@NonNull String cameraId, @NonNull String physicalCameraId,
            float zoomRatio, float focalLength, int equivalentFocalLength) {
        mCameraId = cameraId;
        mPhysicalCameraId = physicalCameraId;
        mZoomRatio = zoomRatio;
        mFocalLength = focalLength;
        mEquivalentFocalLength = equivalentFocalLength;
    }

    /**
     * A lens as a backend reads it off its camera.
     *
     * @param sensorDiagonal the diagonal of the lens's sensor in millimetres, which the
     *     35 mm-equivalent focal length is worked out from, or 0 where the camera does not say
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public static CameraLens of(@NonNull String cameraId, @NonNull String physicalCameraId,
            float zoomRatio, float focalLength, float sensorDiagonal) {
        int equivalent = sensorDiagonal > 0f
                ? Math.round(focalLength * FULL_FRAME_DIAGONAL_MM / sensorDiagonal) : 0;
        return new CameraLens(cameraId, physicalCameraId, zoomRatio, focalLength, equivalent);
    }

    /**
     * Where this lens sits on its camera's zoom range, matching its {@link ZoomPreset}: below 1
     * for an ultra-wide, 1 for the main lens and above 1 for a telephoto.
     */
    public float getZoomRatio() {
        return mZoomRatio;
    }

    /** The lens's focal length in millimetres. */
    public float getFocalLength() {
        return mFocalLength;
    }

    /**
     * The focal length a 35 mm camera would need for the same field of view, such as 24 for a
     * typical main lens, or 0 where the camera does not publish its sensor's size.
     */
    public int getEquivalentFocalLength() {
        return mEquivalentFocalLength;
    }

    /** The camera whose lens this is, as CameraManager names it. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public String getCameraId() {
        return mCameraId;
    }

    /** This lens's own camera id, for a stream to be drawn from it alone. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public String getPhysicalCameraId() {
        return mPhysicalCameraId;
    }

    /** Lenses are the same lens when they name the same camera and physical camera. */
    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof CameraLens)) {
            return false;
        }
        CameraLens other = (CameraLens) o;
        return mCameraId.equals(other.mCameraId)
                && mPhysicalCameraId.equals(other.mPhysicalCameraId);
    }

    @Override
    public int hashCode() {
        return 31 * mCameraId.hashCode() + mPhysicalCameraId.hashCode();
    }

    @NonNull
    @Override
    public String toString() {
        return String.format(Locale.US, "CameraLens{%s/%s, %.2fx, %.2f mm, %d mm equivalent}",
                mCameraId, mPhysicalCameraId, mZoomRatio, mFocalLength, mEquivalentFocalLength);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeString(mCameraId);
        dest.writeString(mPhysicalCameraId);
        dest.writeFloat(mZoomRatio);
        dest.writeFloat(mFocalLength);
        dest.writeInt(mEquivalentFocalLength);
    }

    /** Reads a lens back from a parcel, as an app's saved state does. */
    @NonNull
    public static final Creator<CameraLens> CREATOR = new Creator<CameraLens>() {
        @Override
        public CameraLens createFromParcel(@NonNull Parcel source) {
            String cameraId = source.readString();
            String physicalCameraId = source.readString();
            return new CameraLens(cameraId == null ? "" : cameraId,
                    physicalCameraId == null ? "" : physicalCameraId, source.readFloat(),
                    source.readFloat(), source.readInt());
        }

        @Override
        public CameraLens[] newArray(int size) {
            return new CameraLens[size];
        }
    };
}
