package com.xlythe.view.camera.shadow;

import android.graphics.SurfaceTexture;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowSurfaceTexture;

/**
 * A SurfaceTexture whose current image is in a dataspace the test names, as a decoder's or a
 * camera's frames are: {@code getDataSpace()} answers it.
 *
 * <p>Robolectric's own shadow does not model the image a SurfaceTexture has latched, and
 * {@code getDataSpace()}, a native call from Android 13, answers 0 - "unknown" - whatever the
 * test means the frames to be, so code that converts frames by their dataspace (BT.2020 HLG or
 * PQ, limited or full range) cannot be reached.</p>
 *
 * <p>Every SurfaceTexture answers the default, {@link #setDefaultDataSpace}, until it is given
 * one of its own with {@link #setDataSpace}; code under test usually makes its own.</p>
 */
@Implements(SurfaceTexture.class)
public class ShadowDataSpaceSurfaceTexture extends ShadowSurfaceTexture {
    /** What a SurfaceTexture without its own dataspace answers. */
    private static volatile int sDefaultDataSpace;

    /** This one's dataspace, or null to answer the default. */
    private volatile Integer mDataSpace;

    /** Sets what every SurfaceTexture without its own dataspace answers. */
    public static void setDefaultDataSpace(int dataSpace) {
        sDefaultDataSpace = dataSpace;
    }

    /** Sets what this SurfaceTexture answers. */
    public void setDataSpace(int dataSpace) {
        mDataSpace = dataSpace;
    }

    @Implementation(minSdk = 33)
    protected int getDataSpace() {
        Integer dataSpace = mDataSpace;
        return dataSpace != null ? dataSpace : sDefaultDataSpace;
    }

    @Resetter
    public static void reset() {
        sDefaultDataSpace = 0;
    }
}
