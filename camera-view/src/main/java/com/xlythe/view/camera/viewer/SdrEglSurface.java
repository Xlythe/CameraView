package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGL11;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.egl.EGLSurface;

/**
 * An OpenGL ES 2.0 context with an 8-bit config, through EGL 1.0, which every release has, and the
 * window surface it draws into: how the photo sphere draws onto its TextureView.
 *
 * <p>Every method must be called on the thread that made the instance.</p>
 */
final class SdrEglSurface {
    /** EGL_RENDERABLE_TYPE, which EGL 1.0 does not name. */
    private static final int EGL_RENDERABLE_TYPE = 0x3040;

    /** EGL_OPENGL_ES2_BIT. */
    private static final int EGL_OPENGL_ES2_BIT = 4;

    /** EGL_CONTEXT_CLIENT_VERSION. */
    private static final int EGL_CONTEXT_CLIENT_VERSION = 0x3098;

    /** EGL. */
    private final EGL10 mEgl;

    /** The default display. */
    private final EGLDisplay mDisplay;

    /** The 8-bit config. */
    private final EGLConfig mConfig;

    /** The OpenGL ES 2.0 context. */
    private final EGLContext mContext;

    /** The window surface, or EGL_NO_SURFACE. */
    private EGLSurface mSurface = EGL10.EGL_NO_SURFACE;

    /** What the surface draws into, or null. */
    @Nullable
    private Object mWindow;

    private SdrEglSurface(@NonNull EGL10 egl, @NonNull EGLDisplay display,
            @NonNull EGLConfig config, @NonNull EGLContext context) {
        mEgl = egl;
        mDisplay = display;
        mConfig = config;
        mContext = context;
    }

    /** Makes the context, or returns null and says why. */
    @WorkerThread
    @Nullable
    static SdrEglSurface create() {
        EGL10 egl;
        try {
            egl = (EGL10) EGLContext.getEGL();
        } catch (LinkageError noEgl10) {
            // A runtime without EGL 1.0's classes, as a JVM test's is, has nothing to draw with.
            Log.e(TAG, "EGL 1.0 is missing", noEgl10);
            return null;
        }
        EGLDisplay display = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY);
        if (display == EGL10.EGL_NO_DISPLAY || !egl.eglInitialize(display, null)) {
            Log.e(TAG, "Unable to initialize EGL: " + egl.eglGetError());
            return null;
        }
        int[] attributes = {
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!egl.eglChooseConfig(display, attributes, configs, 1, count) || count[0] == 0) {
            Log.e(TAG, "No EGL config for the photo sphere: " + egl.eglGetError());
            return null;
        }
        EGLContext context = egl.eglCreateContext(display, configs[0], EGL10.EGL_NO_CONTEXT,
                new int[] {EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE});
        if (context == null || context == EGL10.EGL_NO_CONTEXT) {
            Log.e(TAG, "Unable to make a GL context: " + egl.eglGetError());
            return null;
        }
        return new SdrEglSurface(egl, display, configs[0], context);
    }

    /** The config, which the renderer is handed with a new context. */
    @NonNull
    EGLConfig getConfig() {
        return mConfig;
    }

    /** The window drawn into, or null. */
    @Nullable
    Object getWindow() {
        return mWindow;
    }

    /** Makes a surface over a window and makes it current. False, and says why, if not. */
    @WorkerThread
    boolean setWindow(@NonNull Object window) {
        destroySurface();
        mSurface = mEgl.eglCreateWindowSurface(mDisplay, mConfig, window, null);
        if (mSurface == null || mSurface == EGL10.EGL_NO_SURFACE
                || !mEgl.eglMakeCurrent(mDisplay, mSurface, mSurface, mContext)) {
            Log.e(TAG, "Unable to draw into the photo sphere's surface: " + mEgl.eglGetError());
            destroySurface();
            return false;
        }
        mWindow = window;
        return true;
    }

    /** The surface's width, or -1 without one. */
    @WorkerThread
    int getWidth() {
        return query(EGL10.EGL_WIDTH);
    }

    /** The surface's height, or -1 without one. */
    @WorkerThread
    int getHeight() {
        return query(EGL10.EGL_HEIGHT);
    }

    private int query(int attribute) {
        int[] value = new int[1];
        return mSurface != EGL10.EGL_NO_SURFACE
                && mEgl.eglQuerySurface(mDisplay, mSurface, attribute, value) ? value[0] : -1;
    }

    /** Publishes what has been drawn. False if the context was lost and has to be made again. */
    @WorkerThread
    boolean swapBuffers() {
        return mEgl.eglSwapBuffers(mDisplay, mSurface)
                || mEgl.eglGetError() != EGL11.EGL_CONTEXT_LOST;
    }

    /** Gives the surface back, keeping the context. */
    @WorkerThread
    void destroySurface() {
        if (mSurface != null && mSurface != EGL10.EGL_NO_SURFACE) {
            mEgl.eglMakeCurrent(mDisplay, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE,
                    EGL10.EGL_NO_CONTEXT);
            mEgl.eglDestroySurface(mDisplay, mSurface);
        }
        mSurface = EGL10.EGL_NO_SURFACE;
        mWindow = null;
    }

    /** Gives the surface and the context back. */
    @WorkerThread
    void release() {
        destroySurface();
        mEgl.eglDestroyContext(mDisplay, mContext);
    }
}
