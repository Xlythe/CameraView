package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.TextureView;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.gl.HdrEglSurface;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Draws a GL renderer into a TextureView, on a thread of its own, a frame each time one is asked
 * for, in SDR or, while its owner asks for it, in HDR.
 *
 * <p>A TextureView rather than a SurfaceView because it is part of the view hierarchy: it is
 * clipped, faded, animated and covered like any other view, which a SurfaceView, a hole cut
 * through the window to a surface behind it, is not. From Android 14 a TextureView draws a 10-bit
 * HLG or PQ buffer as HDR in a window in HDR colour mode, so HDR is drawn into the same texture,
 * in the colour space the owner names with {@link #setHdrMode}.</p>
 *
 * <p>The renderer hears onSurfaceCreated for each new GL context: one each time drawing starts
 * after there was nowhere to draw, one each time it moves between SDR and HDR, whose configs
 * differ, and again if the context is lost. SDR is drawn through an {@link SdrEglSurface}, HDR
 * through an {@link HdrEglSurface}.</p>
 */
final class GlTextureView extends TextureView implements TextureView.SurfaceTextureListener {
    /** A renderer that can draw into an HDR surface as well. */
    interface Renderer extends GLSurfaceView.Renderer {
        /**
         * What the surface is drawn in, told on the GL thread each time the surface changes, and
         * before onSurfaceCreated for a new context.
         */
        @WorkerThread
        void setColorMode(@HdrEglSurface.ColorSpace int mode);

        /** Whether a new context can draw in the mode it was told, asked after creating it. */
        @WorkerThread
        boolean canDrawColorMode();

        /**
         * The context is about to go, told while it is still current, so that what outlives it,
         * such as a video's SurfaceTexture, can let go of it first. Not told for a context whose
         * window has already gone.
         */
        @WorkerThread
        void onContextReleasing();
    }

    /** Hears that HDR cannot be drawn here. */
    interface HdrListener {
        @MainThread
        void onHdrUnavailable();
    }

    /** What draws each frame. */
    @NonNull
    private final Renderer mRenderer;

    /** Tells the owner, on the main thread, that HDR cannot be drawn here. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /** Hears that HDR cannot be drawn here, or null. */
    @Nullable
    private HdrListener mHdrListener;

    /** The TextureView's surface, while it has one. */
    @Nullable
    private SurfaceTexture mTexture;

    /** What the texture is drawn in: an HDR colour space, or NONE for SDR. */
    @HdrEglSurface.ColorSpace
    private int mHdrMode = HdrEglSurface.NONE;

    /** The thread drawing, while there is somewhere to draw. */
    @Nullable
    private volatile RenderThread mThread;

    GlTextureView(@NonNull Context context, @NonNull Renderer renderer) {
        super(context);
        mRenderer = renderer;
        setSurfaceTextureListener(this);
    }

    /** Hears that HDR cannot be drawn here. */
    @MainThread
    void setHdrListener(@Nullable HdrListener listener) {
        mHdrListener = listener;
    }

    /** Draws the texture in an HDR colour space from now on, or in SDR for NONE. */
    @MainThread
    void setHdrMode(@HdrEglSurface.ColorSpace int mode) {
        if (mode == mHdrMode) {
            return;
        }
        mHdrMode = mode;
        updateTarget();
    }

    /** What the texture is drawn in, for tests. */
    @VisibleForTesting
    @HdrEglSurface.ColorSpace
    int getHdrMode() {
        return mHdrMode;
    }

    /** Asks for a frame. Requests made before the last one is drawn are drawn together. */
    @AnyThread
    void requestRender() {
        RenderThread thread = mThread;
        if (thread != null) {
            thread.requestRender();
        }
    }

    @MainThread
    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width,
            int height) {
        mTexture = surface;
        updateTarget();
    }

    @MainThread
    @Override
    public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width,
            int height) {
        // The thread reads the surface's size before each frame.
        requestRender();
    }

    /** Hands the surface to the thread to release, once it has stopped drawing into it. */
    @MainThread
    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
        mTexture = null;
        RenderThread thread = mThread;
        if (thread == null) {
            return true;
        }
        thread.releaseTexture(surface);
        updateTarget();
        return false;
    }

    @MainThread
    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {}

    /**
     * Points the thread at the TextureView's surface, in the mode asked for, starting one if need
     * be; or stops it when there is no surface.
     */
    @MainThread
    private void updateTarget() {
        Object window = mTexture;
        int mode = mHdrMode;
        RenderThread thread = mThread;
        if (window == null) {
            if (thread != null) {
                mThread = null;
                thread.finish();
            }
            return;
        }
        if (thread == null) {
            thread = new RenderThread(mRenderer, this::onHdrFailed);
            mThread = thread;
            thread.start();
        }
        thread.setTarget(window, mode);
    }

    /** Hears from the thread that it cannot draw in HDR, and has gone back to SDR. */
    @AnyThread
    private void onHdrFailed() {
        mMainHandler.post(() -> {
            HdrListener listener = mHdrListener;
            if (listener != null) {
                listener.onHdrUnavailable();
            }
        });
    }

    /** Owns the GL context, and draws into whichever surface it was last pointed at. */
    private static final class RenderThread extends HandlerThread {
        /** What draws each frame. */
        @NonNull
        private final Renderer mRenderer;

        /** Told when HDR cannot be drawn here. */
        @NonNull
        private final Runnable mHdrFailed;

        /** Whether a frame has been asked for and not yet drawn. */
        private final AtomicBoolean mFramePending = new AtomicBoolean();

        /** Draws the frame asked for. */
        private final Runnable mDraw = this::draw;

        /** Where the thread's work is posted; null until its looper is ready. */
        @Nullable
        private volatile Handler mHandler;

        /** The window to draw into, a SurfaceTexture or a Surface. Only the thread uses these. */
        @Nullable
        private Object mWindow;

        /** What the window is drawn in. */
        @HdrEglSurface.ColorSpace
        private int mMode = HdrEglSurface.NONE;

        /** The SDR context and its surface, while drawing in SDR. */
        @Nullable
        private SdrEglSurface mSdr;

        /** The HDR context and its surface, while drawing in HDR. */
        @Nullable
        private HdrEglSurface mHdr;

        /** The surface's width as the renderer was last told, or -1 to tell it again. */
        private int mWidth = -1;

        /** Its height. */
        private int mHeight = -1;

        RenderThread(@NonNull Renderer renderer, @NonNull Runnable hdrFailed) {
            super("PhotosphereRender");
            mRenderer = renderer;
            mHdrFailed = hdrFailed;
        }

        @Override
        protected void onLooperPrepared() {
            mHandler = new Handler(getLooper());
        }

        @AnyThread
        void requestRender() {
            Handler handler = mHandler;
            if (handler != null && mFramePending.compareAndSet(false, true)) {
                handler.post(mDraw);
            }
        }

        /** Draws into a window from now on, in a mode. */
        @AnyThread
        void setTarget(@NonNull Object window, @HdrEglSurface.ColorSpace int mode) {
            post(() -> {
                mWindow = window;
                mMode = mode;
                retarget();
            });
        }

        /** Releases the TextureView's surface once nothing draws into it. */
        @AnyThread
        void releaseTexture(@NonNull SurfaceTexture texture) {
            post(() -> {
                forget(texture);
                texture.release();
            });
        }

        @AnyThread
        void finish() {
            post(() -> {
                releaseSdr();
                releaseHdr();
                quit();
            });
        }

        /** Runs on the thread; getLooper waits for the looper if the thread is still starting. */
        @AnyThread
        private void post(@NonNull Runnable runnable) {
            Handler handler = mHandler;
            (handler != null ? handler : new Handler(getLooper())).post(runnable);
        }

        /** Stops drawing into a window that is going. */
        @WorkerThread
        private void forget(@NonNull Object window) {
            SdrEglSurface sdr = mSdr;
            if (sdr != null && sdr.getWindow() == window) {
                sdr.destroySurface();
            }
            if (Build.VERSION.SDK_INT >= 17 && mHdr != null && mHdr.getWindow() == window) {
                releaseHdr();
            }
            if (mWindow == window) {
                mWindow = null;
            }
        }

        /**
         * Makes the surface for the current window, and a context for it if the one there is
         * draws the other way, and draws.
         */
        @WorkerThread
        private void retarget() {
            // Only an Android 14 or later view asks for HDR; the check is for the compiler.
            if (mMode != HdrEglSurface.NONE && Build.VERSION.SDK_INT >= 17) {
                releaseSdr();
                retargetHdr();
                return;
            }
            releaseHdr();
            retargetSdr();
        }

        @WorkerThread
        private void retargetSdr() {
            Object window = mWindow;
            SdrEglSurface sdr = mSdr;
            if (sdr != null && window != null && sdr.getWindow() == window) {
                draw();
                return;
            }
            if (sdr != null) {
                sdr.destroySurface();
            }
            if (window == null) {
                return;
            }
            boolean created = false;
            if (sdr == null) {
                sdr = SdrEglSurface.create();
                if (sdr == null) {
                    return;
                }
                mSdr = sdr;
                created = true;
            }
            if (!sdr.setWindow(window)) {
                return;
            }
            mRenderer.setColorMode(HdrEglSurface.NONE);
            if (created) {
                mRenderer.onSurfaceCreated(null, sdr.getConfig());
            }
            mWidth = -1;
            mHeight = -1;
            draw();
        }

        @RequiresApi(17)
        @WorkerThread
        private void retargetHdr() {
            Object window = mWindow;
            if (window == null) {
                releaseHdr();
                return;
            }
            HdrEglSurface hdr = mHdr;
            if (hdr != null && hdr.getWindow() == window) {
                if (hdr.getColorSpace() != mMode) {
                    try {
                        hdr.setColorSpace(mMode);
                    } catch (IllegalStateException e) {
                        Log.e(TAG, "Unable to change the photo sphere's colour space", e);
                        releaseHdr();
                        failed();
                        return;
                    }
                    mRenderer.setColorMode(mMode);
                }
                draw();
                return;
            }
            releaseHdr();
            try {
                hdr = new HdrEglSurface(window, mMode);
            } catch (IllegalStateException e) {
                Log.e(TAG, "Unable to draw the photo sphere in HDR", e);
                failed();
                return;
            }
            mHdr = hdr;
            mRenderer.setColorMode(mMode);
            mRenderer.onSurfaceCreated(null, null);
            if (!mRenderer.canDrawColorMode()) {
                Log.w(TAG, "The photo sphere cannot draw in HDR on this GPU");
                releaseHdr();
                failed();
                return;
            }
            mWidth = -1;
            mHeight = -1;
            draw();
        }

        /** Gives up on HDR, and draws the same window in SDR instead. */
        @WorkerThread
        private void failed() {
            mMode = HdrEglSurface.NONE;
            retargetSdr();
            mHdrFailed.run();
        }

        @WorkerThread
        private void draw() {
            mFramePending.set(false);
            if (Build.VERSION.SDK_INT >= 17 && mHdr != null) {
                drawHdr(mHdr);
                return;
            }
            SdrEglSurface sdr = mSdr;
            if (sdr == null || sdr.getWindow() == null) {
                return;
            }
            drawFrame(sdr.getWidth(), sdr.getHeight());
            if (!sdr.swapBuffers()) {
                // The textures went with the context; the renderer is told and starts again.
                Log.w(TAG, "The photo sphere's GL context was lost; making another");
                releaseSdr();
                retarget();
            }
        }

        @RequiresApi(17)
        @WorkerThread
        private void drawHdr(@NonNull HdrEglSurface hdr) {
            drawFrame(hdr.getWidth(), hdr.getHeight());
            if (!hdr.swapBuffers() && HdrEglSurface.isContextLost()) {
                Log.w(TAG, "The photo sphere's HDR context was lost; making another");
                releaseHdr();
                retarget();
            }
        }

        /** Tells the renderer the surface's size if it changed, and has it draw a frame. */
        @WorkerThread
        private void drawFrame(int width, int height) {
            if (width != mWidth || height != mHeight) {
                mWidth = width;
                mHeight = height;
                mRenderer.onSurfaceChanged(null, width, height);
            }
            mRenderer.onDrawFrame(null);
        }

        /** Gives back the SDR context and its surface, if there are any. */
        @WorkerThread
        private void releaseSdr() {
            SdrEglSurface sdr = mSdr;
            if (sdr != null) {
                mSdr = null;
                // Only a context with a surface is still current; one whose window has gone
                // keeps nothing worth moving.
                if (sdr.getWindow() != null) {
                    mRenderer.onContextReleasing();
                }
                sdr.release();
            }
        }

        /** Gives back the HDR context and its surface, if there are any. */
        @WorkerThread
        private void releaseHdr() {
            HdrEglSurface hdr = mHdr;
            if (hdr != null && Build.VERSION.SDK_INT >= 17) {
                mHdr = null;
                mRenderer.onContextReleasing();
                hdr.release();
            }
        }
    }
}
