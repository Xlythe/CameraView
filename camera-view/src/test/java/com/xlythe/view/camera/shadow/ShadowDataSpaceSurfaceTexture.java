package com.xlythe.view.camera.shadow;

import android.graphics.SurfaceTexture;
import android.os.Handler;

import androidx.annotation.Nullable;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowSurfaceTexture;

import java.util.ArrayList;
import java.util.List;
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
 * another, which Robolectric's shadow lets pass unseen, and lets a test say a frame has arrived:
 * nothing produces one under Robolectric.</p>
 */
@Implements(SurfaceTexture.class)
public class ShadowDataSpaceSurfaceTexture extends ShadowSurfaceTexture {
    /** What a SurfaceTexture without its own dataspace answers. */
    private static volatile int sDefaultDataSpace;

    /** How many times a SurfaceTexture has been detached from its GL context. */
    private static final AtomicInteger sDetaches = new AtomicInteger();

    /** How many times a SurfaceTexture has been attached to a GL context after a detach. */
    private static final AtomicInteger sAttaches = new AtomicInteger();

    /** The SurfaceTextures with a frame listener, told when a test delivers a frame. */
    private static final List<ShadowDataSpaceSurfaceTexture> sListening = new ArrayList<>();

    /** The SurfaceTexture this shadows. */
    @RealObject
    private SurfaceTexture mRealTexture;

    /** Told of each frame a test delivers, or null. */
    @Nullable
    private volatile SurfaceTexture.OnFrameAvailableListener mFrameListener;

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

    /** Tells every SurfaceTexture with a frame listener that a frame has arrived. */
    public static void deliverFrames() {
        List<ShadowDataSpaceSurfaceTexture> listening;
        synchronized (sListening) {
            listening = new ArrayList<>(sListening);
        }
        for (ShadowDataSpaceSurfaceTexture shadow : listening) {
            SurfaceTexture.OnFrameAvailableListener listener = shadow.mFrameListener;
            if (listener != null) {
                listener.onFrameAvailable(shadow.mRealTexture);
            }
        }
    }

    @Implementation
    protected void setOnFrameAvailableListener(
            @Nullable SurfaceTexture.OnFrameAvailableListener listener) {
        setOnFrameAvailableListener(listener, null);
    }

    @Implementation
    protected void setOnFrameAvailableListener(
            @Nullable SurfaceTexture.OnFrameAvailableListener listener, @Nullable Handler handler) {
        mFrameListener = listener;
        synchronized (sListening) {
            sListening.remove(this);
            if (listener != null) {
                sListening.add(this);
            }
        }
    }

    @Implementation
    protected void release() {
        synchronized (sListening) {
            sListening.remove(this);
        }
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
        synchronized (sListening) {
            sListening.clear();
        }
    }
}
