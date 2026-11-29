package com.xlythe.view.camera.gl;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Draws an HDR stream onto an HDR window through GL, placed anywhere in it: turned, mirrored or
 * scaled, which a stream written straight into a SurfaceView cannot be.
 *
 * <p>The stream writes into an input surface of the relay's own; each frame is sampled as raw
 * Y'CbCr, turned into R'G'B' as its dataspace says ({@link HdrYuv}), and drawn as a quad whose
 * corners the owner gives in the window surface's coordinates, into an {@link HdrEglSurface} in
 * the stream's colour space. Frames that arrive in another HDR colour space move the window to
 * it. Everything outside the quad is transparent.</p>
 *
 * <p>Needs Android 13, where frames say what dataspace they are in, and GL_EXT_YUV_target; where
 * the GPU lacks it, or EGL refuses the window, {@link Listener#onFailed()} says so.</p>
 */
@RequiresApi(HdrYuv.MIN_SDK)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class HdrRelay {
    /** Hears from the relay, on the main thread. */
    public interface Listener {
        /** The surface the stream is to write into. */
        @MainThread
        void onInputSurface(@NonNull Surface surface);

        /** The relay cannot draw here: no 10-bit window, or a GPU that cannot sample Y'CbCr. */
        @MainThread
        void onFailed();
    }

    /** How long the main thread waits for the relay to stop drawing into a window that goes. */
    private static final long RELEASE_TIMEOUT_MILLIS = 1000;

    private static final String VERTEX_SHADER =
            "#version 300 es\n"
            + "uniform mat4 uTexMatrix;\n"
            + "in vec2 aPosition;\n"
            + "in vec2 aTexCoord;\n"
            + "out vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPosition, 0.0, 1.0);\n"
            + "  vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;\n"
            + "}\n";

    private static final String FRAGMENT_SHADER =
            "#version 300 es\n"
            + "#extension GL_EXT_YUV_target : require\n"
            + "precision highp float;\n"
            + HdrYuv.SAMPLE_FUNCTION
            + "in vec2 vTexCoord;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  outColor = vec4(sampleHdr(vTexCoord), 1.0);\n"
            + "}\n";

    /**
     * Texture coordinates of the quad's corners, in the order the owner gives them: the frame's
     * top left, top right, bottom left, bottom right. A frame's coordinates count up from its
     * bottom, and the SurfaceTexture's matrix turns them as the producer asked.
     */
    private static final float[] TEXTURE_CORNERS = {0, 1, 1, 1, 0, 0, 1, 0};

    /** Bytes in a float, for buffers. */
    private static final int BYTES_PER_FLOAT = 4;

    /** Runs the GL work. */
    private final HandlerThread mThread = new HandlerThread("HdrRelay");
    /** Posts to the GL thread. */
    private final Handler mHandler;
    /** Posts back to the main thread. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** Hears from the relay. */
    private final Listener mListener;
    /** Guards what the main thread hands over. */
    private final Object mLock = new Object();
    /** Where the frame's corners go, in the window's clip coordinates, as last given. */
    @GuardedBy("mLock")
    private final float[] mCorners = {-1, 1, 1, 1, -1, -1, 1, -1};
    /** The input buffer size, or 0 to leave it to the producer. */
    @GuardedBy("mLock")
    private int mInputWidth;
    /** Its height. */
    @GuardedBy("mLock")
    private int mInputHeight;

    /** The window drawn into. Only the GL thread uses these. */
    @Nullable
    private HdrEglSurface mWindow;
    /** The input's texture. */
    private int mTexture;
    /** The input. */
    @Nullable
    private SurfaceTexture mInput;
    /** The input's surface, released with it. */
    @Nullable
    private Surface mInputSurface;
    /** The program. */
    private int mProgram;
    /** The frame's own transform, read each frame. */
    private final float[] mTexMatrix = new float[16];
    /** The dataspace of the last frame, or -1 before the first. */
    private int mDataspace = -1;
    /** The conversion for that dataspace. */
    @NonNull
    private float[] mYuvToRgb = HdrYuv.yuvToRgb(0);
    /** The corners, copied for each frame. */
    private final float[] mFrameCorners = new float[8];
    /** Vertex data. */
    private final FloatBuffer mPositions = floats(8);
    /** Texture coordinates. */
    private final FloatBuffer mTexCoords = floats(8);

    /**
     * Starts the relay drawing into a window in a colour space. The input surface arrives through
     * the listener once the GL context is up.
     */
    @MainThread
    public HdrRelay(@NonNull Surface window, @HdrEglSurface.ColorSpace int colorSpace,
            @NonNull Listener listener) {
        mListener = listener;
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
        mTexCoords.put(TEXTURE_CORNERS).position(0);
        mHandler.post(() -> start(window, colorSpace));
    }

    /**
     * Places the frame: its top-left, top-right, bottom-left and bottom-right corners, as eight
     * floats, in the window's clip coordinates (-1 to 1, y up).
     */
    @AnyThread
    public void setCorners(@NonNull float[] corners) {
        synchronized (mLock) {
            System.arraycopy(corners, 0, mCorners, 0, 8);
        }
        mHandler.post(this::draw);
    }

    /** Sizes the input's buffers, for a producer such as a camera that takes its size from it. */
    @AnyThread
    public void setInputSize(int width, int height) {
        synchronized (mLock) {
            mInputWidth = width;
            mInputHeight = height;
        }
        mHandler.post(() -> {
            SurfaceTexture input = mInput;
            if (input != null && width > 0 && height > 0) {
                input.setDefaultBufferSize(width, height);
            }
        });
    }

    /** Stops drawing and lets everything go, waiting a while until the window is let go of. */
    @MainThread
    public void release() {
        CountDownLatch released = new CountDownLatch(1);
        mHandler.post(() -> {
            stop();
            released.countDown();
            mThread.quit();
        });
        try {
            if (!released.await(RELEASE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "The HDR relay is still drawing into a surface that is going");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Where a frame's corners go in clip coordinates, for the frame's corners at these points of
     * a window this size, in pixels with y down.
     *
     * @param points the frame's top-left, top-right, bottom-left and bottom-right corners, as x
     *     and y in the window surface's pixels
     */
    @AnyThread
    @NonNull
    public static float[] toClip(@NonNull float[] points, int windowWidth, int windowHeight) {
        float[] clip = new float[8];
        for (int i = 0; i < 4; i++) {
            clip[2 * i] = points[2 * i] / windowWidth * 2f - 1f;
            clip[2 * i + 1] = 1f - points[2 * i + 1] / windowHeight * 2f;
        }
        return clip;
    }

    @WorkerThread
    private void start(@NonNull Surface window, @HdrEglSurface.ColorSpace int colorSpace) {
        try {
            mWindow = new HdrEglSurface(window, colorSpace);
        } catch (IllegalStateException e) {
            Log.w(TAG, "The HDR relay has no 10-bit window here", e);
            fail();
            return;
        }
        if (!HdrYuv.canSample(GLES20.glGetString(GLES20.GL_EXTENSIONS))) {
            Log.w(TAG, "The HDR relay's GPU cannot sample a stream's Y'CbCr");
            fail();
            return;
        }
        mProgram = link();
        if (mProgram == 0) {
            fail();
            return;
        }
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        mTexture = names[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        SurfaceTexture input = new SurfaceTexture(mTexture);
        int width;
        int height;
        synchronized (mLock) {
            width = mInputWidth;
            height = mInputHeight;
        }
        if (width > 0 && height > 0) {
            input.setDefaultBufferSize(width, height);
        }
        input.setOnFrameAvailableListener(texture -> draw(), mHandler);
        mInput = input;
        Surface surface = new Surface(input);
        mInputSurface = surface;
        mMainHandler.post(() -> mListener.onInputSurface(surface));
        clear();
    }

    /** Latches the newest frame, if any, and draws it where the corners say. */
    @WorkerThread
    private void draw() {
        HdrEglSurface window = mWindow;
        SurfaceTexture input = mInput;
        if (window == null || input == null) {
            return;
        }
        try {
            input.updateTexImage();
        } catch (RuntimeException abandoned) {
            Log.w(TAG, "The HDR relay's input was abandoned", abandoned);
            return;
        }
        input.getTransformMatrix(mTexMatrix);
        int dataspace = input.getDataSpace();
        if (dataspace != mDataspace) {
            mDataspace = dataspace;
            mYuvToRgb = HdrYuv.yuvToRgb(dataspace);
            int colorSpace = HdrYuv.colorSpaceOf(dataspace);
            if (colorSpace != HdrEglSurface.NONE && colorSpace != window.getColorSpace()) {
                try {
                    window.setColorSpace(colorSpace);
                } catch (IllegalStateException e) {
                    Log.w(TAG, "The HDR relay cannot move its window to the frames' colour space",
                            e);
                    fail();
                    return;
                }
            }
        }
        synchronized (mLock) {
            System.arraycopy(mCorners, 0, mFrameCorners, 0, 8);
        }
        mPositions.put(mFrameCorners).position(0);
        GLES20.glViewport(0, 0, window.getWidth(), window.getHeight());
        GLES20.glClearColor(0f, 0f, 0f, 0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(mProgram);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(mProgram, "uTexMatrix"), 1, false,
                mTexMatrix, 0);
        GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(mProgram, "uYuvToRgb"), 1, false,
                mYuvToRgb, 0);
        GLES20.glUniform3fv(GLES20.glGetUniformLocation(mProgram, "uYuvOffset"), 1, mYuvToRgb,
                9);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexture);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(mProgram, "uTexture"), 0);
        int position = GLES20.glGetAttribLocation(mProgram, "aPosition");
        int texCoord = GLES20.glGetAttribLocation(mProgram, "aTexCoord");
        GLES20.glEnableVertexAttribArray(position);
        GLES20.glEnableVertexAttribArray(texCoord);
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 2 * BYTES_PER_FLOAT,
                mPositions);
        GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 2 * BYTES_PER_FLOAT,
                mTexCoords);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(position);
        GLES20.glDisableVertexAttribArray(texCoord);
        window.swapBuffers();
    }

    /** Clears the window, so nothing shows before the first frame. */
    @WorkerThread
    private void clear() {
        HdrEglSurface window = mWindow;
        if (window == null) {
            return;
        }
        GLES20.glClearColor(0f, 0f, 0f, 0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        window.swapBuffers();
    }

    @WorkerThread
    private void fail() {
        stop();
        mMainHandler.post(mListener::onFailed);
    }

    @WorkerThread
    private void stop() {
        if (mInput != null) {
            mInput.release();
            mInput = null;
        }
        if (mInputSurface != null) {
            mInputSurface.release();
            mInputSurface = null;
        }
        if (mWindow != null) {
            if (mTexture != 0) {
                GLES20.glDeleteTextures(1, new int[] {mTexture}, 0);
                mTexture = 0;
            }
            if (mProgram != 0) {
                GLES20.glDeleteProgram(mProgram);
                mProgram = 0;
            }
            mWindow.release();
            mWindow = null;
        }
    }

    /** The relay's GL thread, for tests. */
    @VisibleForTesting
    @NonNull
    Looper getLooper() {
        return mThread.getLooper();
    }

    private static int link() {
        int vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        if (vertex == 0 || fragment == 0) {
            return 0;
        }
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            Log.e(TAG, "Unable to link the HDR relay's program: "
                    + GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    private static int compile(int type, @NonNull String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            Log.e(TAG, "Unable to compile an HDR relay shader: "
                    + GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    @NonNull
    private static FloatBuffer floats(int count) {
        return ByteBuffer.allocateDirect(count * BYTES_PER_FLOAT).order(ByteOrder.nativeOrder())
                .asFloatBuffer();
    }
}
