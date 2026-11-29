package com.xlythe.view.camera.gl;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.MediaTags;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import javax.microedition.khronos.egl.EGL10;

/**
 * A 10-bit (RGBA_1010102) EGL window surface in BT.2020 HLG or BT.2020 PQ, and the OpenGL ES 3.0
 * context that draws into it: how HDR is drawn through GL.
 *
 * <p>The compositor gets the surface's buffers with the dataspace its colour space names, so code
 * values drawn here reach the display as HLG or PQ, as a video played straight onto a SurfaceView
 * does. Drawing into anything the view hierarchy composites instead, such as a TextureView, ends
 * in 8 bits, tone-mapped. The window is normally a SurfaceView's surface, shown through
 * {@link com.xlythe.view.camera.HdrSurface}.</p>
 *
 * <p>{@link #isSupported} says, once per process, whether EGL offers the colour space and a 10-bit
 * config; the constructor throws where making the context or surface fails anyway. Either way the
 * caller draws in SDR as it would have otherwise.</p>
 *
 * <p>Every method other than the static ones must be called on the thread that made the
 * instance. Drawing needs EGL 1.4, from Android 4.2; the static helpers load on every
 * release.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class HdrEglSurface {
    /** No HDR colour space: drawn in SDR, elsewhere. */
    public static final int NONE = 0;
    /** BT.2020 primaries with the HLG transfer. */
    public static final int HLG = 1;
    /** BT.2020 primaries with the PQ transfer. */
    public static final int PQ = 2;

    /** The colour space a surface is drawn in, or {@link #NONE}. */
    @IntDef({NONE, HLG, PQ})
    @Retention(RetentionPolicy.SOURCE)
    public @interface ColorSpace {}

    /** The OpenGL ES version of the context: 3.0, which shaders sampling raw Y'CbCr need. */
    public static final int GLES_VERSION = 3;

    /** EGL_GL_COLORSPACE_KHR, the window surface attribute that names its colour space. */
    static final int EGL_GL_COLORSPACE_KHR = 0x309D;
    /** EGL_GL_COLORSPACE_BT2020_HLG_EXT. */
    static final int EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540;
    /** EGL_GL_COLORSPACE_BT2020_PQ_EXT. */
    static final int EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340;

    /** The extension that lets a window surface be given a colour space at all. */
    static final String EXTENSION_COLORSPACE = "EGL_KHR_gl_colorspace";
    /** The extension for BT.2020 HLG windows. */
    static final String EXTENSION_HLG = "EGL_EXT_gl_colorspace_bt2020_hlg";
    /** The extension for BT.2020 PQ windows. */
    static final String EXTENSION_PQ = "EGL_EXT_gl_colorspace_bt2020_pq";

    /** EGL_RENDERABLE_TYPE, which EGL 1.0 does not name. */
    static final int EGL_RENDERABLE_TYPE = 0x3040;
    /** EGL_OPENGL_ES3_BIT_KHR. */
    static final int EGL_OPENGL_ES3_BIT = 0x40;

    /** The most configs looked through for a 10-bit one. */
    private static final int MAX_CONFIGS = 32;

    /** Guards what EGL was found to offer. */
    private static final Object sLock = new Object();
    /** Whether EGL has been asked what it offers. */
    private static boolean sAsked;
    /** EGL's extensions, once asked, or null if it could not be. */
    @Nullable
    private static String sExtensions;
    /** Whether EGL has a 10-bit config for an OpenGL ES 3.0 window, once asked. */
    private static boolean sTenBitConfig;

    /** The default display. */
    private final EGLDisplay mDisplay;
    /** The RGBA_1010102 config. */
    private final EGLConfig mConfig;
    /** The OpenGL ES 3.0 context. */
    private final EGLContext mContext;
    /** What the surface draws into: a Surface, SurfaceHolder or SurfaceTexture. */
    private final Object mWindow;
    /** The window surface; EGL_NO_SURFACE between surfaces, set in the constructor. */
    private EGLSurface mSurface;
    /** Its colour space. */
    @ColorSpace
    private int mColorSpace = NONE;

    /**
     * Makes the context and a surface over a window in a colour space, and makes them current.
     *
     * @throws IllegalStateException if EGL will not: no display, no 10-bit config, no context, or
     *     a window surface refused in that colour space
     */
    @RequiresApi(17)
    public HdrEglSurface(@NonNull Object window, @ColorSpace int colorSpace) {
        mWindow = window;
        mSurface = EGL14.EGL_NO_SURFACE;
        mDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (mDisplay == null || mDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("EGL has no default display");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(mDisplay, version, 0, version, 1)) {
            throw new IllegalStateException("EGL would not initialize: " + lastError());
        }
        EGLConfig config = chooseTenBitConfig(mDisplay);
        if (config == null) {
            throw new IllegalStateException("EGL has no 10-bit config");
        }
        mConfig = config;
        mContext = EGL14.eglCreateContext(mDisplay, mConfig, EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, GLES_VERSION, EGL14.EGL_NONE}, 0);
        if (mContext == null || mContext == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("EGL would not create a context: " + lastError());
        }
        try {
            setColorSpace(colorSpace);
        } catch (IllegalStateException e) {
            release();
            throw e;
        }
    }

    /**
     * Whether EGL offers a window in a colour space here: the colour space's extension and a
     * 10-bit config for an OpenGL ES 3.0 window. Asks EGL the first time, on whichever thread.
     */
    @RequiresApi(17)
    @AnyThread
    public static boolean isSupported(@ColorSpace int colorSpace) {
        synchronized (sLock) {
            if (!sAsked) {
                sAsked = true;
                ask();
            }
            return isSupported(sExtensions, sTenBitConfig, colorSpace);
        }
    }

    /**
     * Whether an EGL with these extensions and configs offers a window in a colour space.
     *
     * @param extensions EGL's extensions, or null if it could not be asked
     * @param tenBitConfig whether it has a 10-bit config for an OpenGL ES 3.0 window
     */
    @AnyThread
    static boolean isSupported(@Nullable String extensions, boolean tenBitConfig,
            @ColorSpace int colorSpace) {
        if (colorSpace == NONE || !tenBitConfig) {
            return false;
        }
        return hasExtension(extensions, EXTENSION_COLORSPACE)
                && hasExtension(extensions, colorSpace == HLG ? EXTENSION_HLG : EXTENSION_PQ);
    }

    /** Sets what {@link #isSupported(int)} answers from, as if EGL had said so, for tests. */
    @VisibleForTesting
    public static void setCapabilities(@Nullable String extensions, boolean tenBitConfig) {
        synchronized (sLock) {
            sAsked = true;
            sExtensions = extensions;
            sTenBitConfig = tenBitConfig;
        }
    }

    /** Has {@link #isSupported(int)} ask EGL again, for tests. */
    @VisibleForTesting
    public static void resetCapabilities() {
        synchronized (sLock) {
            sAsked = false;
            sExtensions = null;
            sTenBitConfig = false;
        }
    }

    /** Asks EGL for its extensions and a 10-bit config. */
    @RequiresApi(17)
    private static void ask() {
        try {
            EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            if (display == null || display == EGL14.EGL_NO_DISPLAY
                    || !EGL14.eglInitialize(display, version, 0, version, 1)) {
                return;
            }
            sExtensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS);
            sTenBitConfig = chooseTenBitConfig(display) != null;
            EGL14.eglTerminate(display);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to ask EGL about HDR windows", e);
        }
    }

    /** The colour space a video in a transfer is drawn in: HLG or PQ, or none for SDR. */
    @ColorSpace
    @AnyThread
    public static int forTransfer(@MediaTags.Transfer int transfer) {
        switch (transfer) {
            case MediaTags.TRANSFER_HLG:
                return HLG;
            case MediaTags.TRANSFER_PQ:
                return PQ;
            default:
                return NONE;
        }
    }

    /** Whether a space-separated extension list names an extension, as a whole word. */
    @AnyThread
    public static boolean hasExtension(@Nullable String extensions, @NonNull String extension) {
        if (extensions == null) {
            return false;
        }
        for (String name : extensions.trim().split("\\s+")) {
            if (name.equals(extension)) {
                return true;
            }
        }
        return false;
    }

    /** The EGL colour space of a window in a colour space. */
    @AnyThread
    static int eglColorSpace(@ColorSpace int colorSpace) {
        return colorSpace == PQ ? EGL_GL_COLORSPACE_BT2020_PQ_EXT
                : EGL_GL_COLORSPACE_BT2020_HLG_EXT;
    }

    /** The attributes of a window surface in a colour space. */
    @NonNull
    @AnyThread
    static int[] windowAttributes(@ColorSpace int colorSpace) {
        return new int[] {EGL_GL_COLORSPACE_KHR, eglColorSpace(colorSpace), EGL10.EGL_NONE};
    }

    /** What the config is asked for with: 10 bits a colour, OpenGL ES 3.0, a window. */
    @NonNull
    @AnyThread
    static int[] configAttributes() {
        return new int[] {
                EGL10.EGL_RED_SIZE, 10,
                EGL10.EGL_GREEN_SIZE, 10,
                EGL10.EGL_BLUE_SIZE, 10,
                EGL10.EGL_ALPHA_SIZE, 2,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
                EGL10.EGL_NONE
        };
    }

    /**
     * Whether a config is RGBA_1010102. EGL lists larger configs first among those that match,
     * so an exact one is looked for rather than the first taken.
     */
    @AnyThread
    static boolean isTenBit(int red, int green, int blue, int alpha) {
        return red == 10 && green == 10 && blue == 10 && alpha == 2;
    }

    @RequiresApi(17)
    @Nullable
    private static EGLConfig chooseTenBitConfig(@NonNull EGLDisplay display) {
        EGLConfig[] configs = new EGLConfig[MAX_CONFIGS];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttributes(), 0, configs, 0, configs.length,
                count, 0)) {
            return null;
        }
        for (int i = 0; i < Math.min(count[0], configs.length); i++) {
            EGLConfig config = configs[i];
            if (config != null && isTenBit(attribute(display, config, EGL14.EGL_RED_SIZE),
                    attribute(display, config, EGL14.EGL_GREEN_SIZE),
                    attribute(display, config, EGL14.EGL_BLUE_SIZE),
                    attribute(display, config, EGL14.EGL_ALPHA_SIZE))) {
                return config;
            }
        }
        return null;
    }

    @RequiresApi(17)
    private static int attribute(@NonNull EGLDisplay display, @NonNull EGLConfig config,
            int attribute) {
        int[] value = new int[1];
        return EGL14.eglGetConfigAttrib(display, config, attribute, value, 0) ? value[0] : -1;
    }

    /**
     * Draws in another colour space from now on, through a new surface over the same window,
     * keeping the context and everything in it.
     *
     * @throws IllegalStateException if EGL refuses a surface in that colour space
     */
    @RequiresApi(17)
    public void setColorSpace(@ColorSpace int colorSpace) {
        if (colorSpace == mColorSpace && mSurface != EGL14.EGL_NO_SURFACE) {
            return;
        }
        if (colorSpace == NONE) {
            throw new IllegalStateException("An HDR surface needs an HDR colour space");
        }
        releaseSurface();
        mSurface = EGL14.eglCreateWindowSurface(mDisplay, mConfig, mWindow,
                windowAttributes(colorSpace), 0);
        if (mSurface == null || mSurface == EGL14.EGL_NO_SURFACE) {
            mSurface = EGL14.EGL_NO_SURFACE;
            throw new IllegalStateException("EGL would not make a surface in "
                    + (colorSpace == PQ ? "BT.2020 PQ" : "BT.2020 HLG") + ": " + lastError());
        }
        mColorSpace = colorSpace;
        makeCurrent();
    }

    /** The colour space drawn in. */
    @ColorSpace
    public int getColorSpace() {
        return mColorSpace;
    }

    /** The window drawn into. */
    @NonNull
    public Object getWindow() {
        return mWindow;
    }

    /**
     * Makes the context current against the surface.
     *
     * @throws IllegalStateException if EGL refuses, as it does for a window that has gone
     */
    @RequiresApi(17)
    public void makeCurrent() {
        if (!EGL14.eglMakeCurrent(mDisplay, mSurface, mSurface, mContext)) {
            throw new IllegalStateException("EGL would not make the surface current: "
                    + lastError());
        }
    }

    /** The surface's width, or -1 if EGL will not say. */
    @RequiresApi(17)
    public int getWidth() {
        return query(EGL14.EGL_WIDTH);
    }

    /** The surface's height, or -1 if EGL will not say. */
    @RequiresApi(17)
    public int getHeight() {
        return query(EGL14.EGL_HEIGHT);
    }

    @RequiresApi(17)
    private int query(int attribute) {
        int[] value = new int[1];
        return EGL14.eglQuerySurface(mDisplay, mSurface, attribute, value, 0) ? value[0] : -1;
    }

    /**
     * Publishes what has been drawn. False when it could not be, after which
     * {@link #isContextLost()} says whether the context has to be made again.
     */
    @RequiresApi(17)
    public boolean swapBuffers() {
        return EGL14.eglSwapBuffers(mDisplay, mSurface);
    }

    /** Whether the last EGL call failed because the context was lost. */
    @RequiresApi(17)
    public static boolean isContextLost() {
        return EGL14.eglGetError() == EGL14.EGL_CONTEXT_LOST;
    }

    /** Gives back the surface, the context and the display. */
    @RequiresApi(17)
    public void release() {
        EGL14.eglMakeCurrent(mDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT);
        releaseSurface();
        EGL14.eglDestroyContext(mDisplay, mContext);
        EGL14.eglReleaseThread();
        EGL14.eglTerminate(mDisplay);
    }

    @RequiresApi(17)
    private void releaseSurface() {
        if (mSurface != null && mSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(mDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(mDisplay, mSurface);
        }
        mSurface = EGL14.EGL_NO_SURFACE;
        mColorSpace = NONE;
    }

    @RequiresApi(17)
    @NonNull
    private static String lastError() {
        return "EGL error 0x" + Integer.toHexString(EGL14.eglGetError());
    }
}
