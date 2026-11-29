package com.xlythe.view.camera.shadow;

import android.graphics.SurfaceTexture;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowSurfaceTexture;

import java.util.concurrent.atomic.AtomicInteger;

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
 *
 * <p>It also counts how often a SurfaceTexture is detached from its GL context and attached to
 * another, which Robolectric's shadow lets pass unseen.</p>
 */
@Implements(SurfaceTexture.class)
public class ShadowDataSpaceSurfaceTexture extends ShadowSurfaceTexture {
    /** What a SurfaceTexture without its own dataspace answers. */
    private static volatile int sDefaultDataSpace;

    /** How many times a SurfaceTexture has been detached from its GL context. */
    private static final AtomicInteger sDetaches = new AtomicInteger();

    /** How many times a SurfaceTexture has been attached to a GL context after a detach. */
    private static final AtomicInteger sAttaches = new AtomicInteger();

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

    /** How many times a SurfaceTexture has been detached from its GL context. */
    public static int getDetaches() {
        return sDetaches.get();
    }

    /** How many times a SurfaceTexture has been attached to a new GL context. */
    public static int getAttaches() {
        return sAttaches.get();
    }

    @Implementation
    protected void detachFromGLContext() {
        sDetaches.incrementAndGet();
    }

    @Implementation
    protected void attachToGLContext(int texName) {
        sAttaches.incrementAndGet();
    }

    @Resetter
    public static void reset() {
        sDefaultDataSpace = 0;
        sDetaches.set(0);
        sAttaches.set(0);
    }
}
