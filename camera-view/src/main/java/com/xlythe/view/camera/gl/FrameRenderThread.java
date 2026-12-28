package com.xlythe.view.camera.gl;

import android.graphics.SurfaceTexture;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.ICameraModule;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The thread that owns the GL context, the camera's {@link SurfaceTexture} and the outputs.
 *
 * <p>One camera stream comes in and any number of surfaces go out: the preview, an encoder, a
 * still. Every frame is drawn once per output, each with its own size and its own transform,
 * because a preview and a recording rarely want the same shape of the same frame.</p>
 *
 * <p>The context belongs to this thread and nothing may touch it from anywhere else, which is why
 * the camera's frames arrive here rather than on the main thread: {@link SurfaceTexture} is given
 * this thread's handler, so a frame is consumed and drawn on the thread that can.</p>
 *
 * <p>A renderer draws every output the right way up as it is shown. An output held some other way
 * round - a recording in the sensor's orientation, a preview in the camera buffer's shape - is
 * drawn through a {@link ShownCanvas} and turned onto it, so that nothing a renderer draws needs
 * to know which way the sensor faces or whether the lens is mirrored.</p>
 *
 * <p>This is the driver. It is as thin as a thing that owns a thread can be, and every decision it
 * makes is in {@link GlMath}, because nothing here can run without a GPU.</p>
 *
 * <p>An HLG camera stream is drawn too, where {@link #setHdrInputAllowed} asked for it before
 * {@link #start} and the GPU can: the frame is converted to HLG R'G'B' ({@link HdrInput}), an
 * {@link HdrFrameRenderer} draws it into a 10-bit canvas, and each output shows that canvas
 * tone-mapped to SDR ({@link HdrToneMap}). Any other renderer, and the still input, are drawn as
 * before.</p>
 */
@RequiresApi(21)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class FrameRenderThread {
    /** Log tag shared with the camera modules. */
    private static final String TAG = ICameraModule.TAG;

    /**
     * How long to wait for the context to come up, or to go away, before giving up on it.
     *
     * <p>Under the five seconds an unresponsive main thread costs an app, because this is waited
     * on from there: a camera being configured is a main-thread operation in every backend here.
     * Two is far longer than bringing an EGL context up takes even on a cold driver, so reaching
     * it means the thread is wedged - which is reported as GL being unavailable rather than held
     * on to until the system kills the app.</p>
     */
    private static final long START_TIMEOUT_SECONDS = 2;

    /**
     * The longest a still waits for the mask made nearest to it before it is drawn with the
     * nearest there is. A model that has started returns one within a few frames; one still
     * starting may take many seconds, and the picture is not held for it.
     */
    private static final long STILL_MASK_WAIT_MILLIS = 1_500;

    /** How often a waiting still looks for its mask. */
    private static final long STILL_MASK_POLL_MILLIS = 15;

    /**
     * A camera texture somebody else fills, and says when they have.
     *
     * <p>ARCore's shared camera is the one there is. The camera writes into a SurfaceTexture of
     * ARCore's, ARCore copies each frame into the texture it was given the name of inside
     * {@code Session.update()}, and it is told of each frame by the camera's capture results
     * rather than by that SurfaceTexture, which it consumes itself. So this thread makes no
     * SurfaceTexture of its own, and draws when {@link #requestFrame} says there may be a frame,
     * asking the owner to {@link #advance} to it.</p>
     *
     * <p>Every method is called on the render thread with the context current.</p>
     */
    public interface ExternalCameraTexture {
        /** Creates the texture to be filled, and returns its name. Called once, at start. */
        int onCreateCameraTexture();

        /**
         * Fills the texture with the newest frame, if there is one it has not been filled with.
         *
         * @return whether it now holds a frame not drawn before
         */
        boolean advance();

        /**
         * The matrix to sample the texture with for the frame {@link #advance} filled it with, as
         * {@link SurfaceTexture#getTransformMatrix} would have given it.
         */
        void getTransformMatrix(@NonNull float[] into);

        /** When that frame was captured, on the clock {@link SurfaceTexture#getTimestamp} uses. */
        long getTimestampNanos();

        /** Lets go of the texture, which this thread never deletes itself. The last call. */
        void onReleaseCameraTexture(int textureName);
    }

    /** Says what is known about the camera's optics and position, frame by frame. */
    public interface GeometrySource {
        /**
         * Fills in the geometry of a frame that has just been consumed, before it is drawn.
         *
         * <p>Called on the render thread with the context current, once for every frame and
         * once for every still, with the geometry already cleared.</p>
         *
         * @param bufferSize the size of the buffer the camera wrote, which decides how much of
         *     the sensor it shows, or null if nobody has said
         */
        void onFrameGeometry(@NonNull FrameGeometry geometry, @Nullable Size bufferSize);
    }

    /** How the matrix a frame is drawn with is arrived at, which is the backend's business. */
    public interface TextureTransform {
        /**
         * @param surfaceTextureMatrix what {@link SurfaceTexture#getTransformMatrix} reported for
         *     this frame
         * @param into receives the 4x4 column-major matrix to draw with. Copy the argument in to
         *     draw the camera's own idea of the frame.
         */
        void onTextureTransform(@NonNull float[] surfaceTextureMatrix, @NonNull float[] into);
    }

    /**
     * How the camera's frames are shown: turned clockwise from the buffer the camera writes,
     * then mirrored left to right or not.
     */
    private static final class Shown {
        /** Before anybody has said: the buffer as it is. */
        private static final Shown AS_WRITTEN = new Shown(0, false);

        /** How far the camera's buffer is turned clockwise to be shown. */
        @GlMath.Rotation private final int mRotation;

        /** Whether it is then shown mirrored left to right, as a front camera's is. */
        private final boolean mMirrored;

        private Shown(@GlMath.Rotation int rotation, boolean mirrored) {
            mRotation = rotation;
            mMirrored = mirrored;
        }
    }

    /** One surface being drawn into, and everything known about how to draw into it. */
    private static final class Output {
        /** The surface drawn into. */
        private final Surface mSurface;
        /** The surface's size in pixels. */
        private final Size mSize;
        /** The size of the frame once this output's transform is applied. */
        private final Size mFrameSize;
        /** How the frame is fitted to the surface. */
        private final GlMath.ScaleType mScaleType;
        /**
         * Turns the camera texture's matrix into the one this output samples with. Replaced when
         * a recording is carried on to another camera; read and written on the render thread.
         */
        private TextureTransform mTransform;
        /**
         * Whether this surface feeds an encoder, which takes its presentation times on the
         * monotonic clock (see {@link GlMath#isOnRealtimeClock}) and loses a frame it is too
         * busy to take rather than holding up the thread.
         */
        private final boolean mEncoder;
        /**
         * Whether the camera's timestamps are on the clock that counts sleep, and have to be
         * moved before an encoder sees them, or compared with that clock by a time-lapse. Null
         * until the first frame decides it, and then kept, because two frames that disagreed
         * would go backwards in time. A recording carried on to another camera decides it again
         * from that camera's first frame, since two cameras may stamp on different clocks.
         */
        @Nullable private Boolean mRealtimeClock;
        /**
         * How this output's frames are shown, for one that has to stay as it was when it began -
         * a recording is tagged once - or null to follow {@link #setShownOrientation}. A recording
         * carried on to another camera takes that camera's. Render thread.
         */
        @Nullable private Shown mShown;
        /**
         * The last presentation time an encoder output was given, or {@link Long#MIN_VALUE}
         * before its first frame. An encoder takes its frames in time order, so one stamped
         * before this is dropped. Render thread.
         */
        private long mLastPresentationNanos = Long.MIN_VALUE;
        /**
         * Whether this output is an HLG window, shown the HLG frames as they are drawn rather
         * than tone-mapped. False for an SDR output, and once EGL has refused the HLG window.
         */
        private boolean mHlg;
        /** The EGL surface wrapping {@link #mSurface}, made on the first frame, or null. */
        @Nullable private EGLSurface mEglSurface;
        /** Set once this output has failed, so a broken surface is not retried every frame. */
        private boolean mFailed;
        /**
         * Where a renderer draws for this output when the output is not the right way up as
         * shown. Made on the first frame that needs it.
         */
        @Nullable private ShownCanvas mCanvas;
        /** Where an HLG frame is drawn for this output, in 10 bits, before it is tone-mapped. */
        @Nullable private ShownCanvas mHdrCanvas;
        /**
         * Set once this output could not be drawn through a canvas, which then has the renderer
         * draw into it directly - turned, but drawn - rather than not at all.
         */
        private boolean mCanvasFailed;
        /**
         * The key of the input this output is drawn from, as given to {@link #addInput}, or null
         * for the camera's main input.
         */
        @Nullable private final Object mInputKey;
        /** Which frames this output keeps and when they play, or null to keep them all as taken. */
        @Nullable private final TimeLapse mTimeLapse;
        /**
         * Called on the render thread when the first frame reaches this encoder output, and then
         * let go; null once called, or where nobody asked. Render thread.
         */
        @Nullable private Runnable mOnFirstFrame;
        /**
         * Whether this output is drawn the camera's frame alone, which nothing the renderer draws
         * lands in: a copy for something that reads the camera's frames, as analysis does.
         */
        private final boolean mPlain;

        private Output(@NonNull Surface surface, @NonNull Size size, @NonNull Size frameSize,
                @NonNull GlMath.ScaleType scaleType, @NonNull TextureTransform transform,
                boolean encoder, @Nullable Shown shown, boolean hlg, @Nullable Object inputKey,
                @Nullable TimeLapse timeLapse) {
            this(surface, size, frameSize, scaleType, transform, encoder, shown, hlg, inputKey,
                    timeLapse, false);
        }

        private Output(@NonNull Surface surface, @NonNull Size size, @NonNull Size frameSize,
                @NonNull GlMath.ScaleType scaleType, @NonNull TextureTransform transform,
                boolean encoder, @Nullable Shown shown, boolean hlg, @Nullable Object inputKey,
                @Nullable TimeLapse timeLapse, boolean plain) {
            mSurface = surface;
            mSize = size;
            mFrameSize = frameSize;
            mScaleType = scaleType;
            mTransform = transform;
            mEncoder = encoder;
            mShown = shown;
            mHlg = hlg;
            mInputKey = inputKey;
            mTimeLapse = timeLapse;
            mPlain = plain;
        }
    }

    /** Something frames are copied into by {@link #addCopy}. */
    public interface FrameCopy {
        /**
         * The surface to copy frames of this size into, or null to copy none of them. Asked
         * before the first frame, and again when the frames' size changes, after which the surface
         * given before is no longer drawn into.
         *
         * @param frameSize the size the camera writes the frames at
         */
        @WorkerThread
        @Nullable
        Target onFrameSize(@NonNull Size frameSize);

        /**
         * Nothing more is drawn into a surface this gave, after {@link #removeCopy} or as the
         * thread stops. Called once on the render thread, or on the caller's where the thread
         * isn't running.
         */
        @AnyThread
        void onCopyEnded();

        /** A surface frames are copied into, and the size they are copied at, which it holds. */
        final class Target {
            /** The surface the frames are drawn into. */
            @NonNull final Surface surface;
            /** The size they are drawn at, which fills the surface. */
            @NonNull final Size size;

            public Target(@NonNull Surface surface, @NonNull Size size) {
                this.surface = surface;
                this.size = size;
            }
        }
    }

    /** Where the frames of one input are copied, for {@link #addCopy}. Render thread only. */
    private static final class Copy {
        /** The key of the input copied, or null for the camera's main input. */
        @Nullable private final Object mInputKey;
        /** The size of the frames last copied, or null before the first. */
        @Nullable private Size mFrameSize;
        /** The output frames of that size are drawn into, or null where none was given. */
        @Nullable private Output mOutput;

        private Copy(@Nullable Object inputKey) {
            mInputKey = inputKey;
        }
    }

    /**
     * A camera stream besides the main one, drawn through the same renderer into outputs of its
     * own.
     *
     * <p>Here because CameraX gives each use case an effect applies to a stream of its own, and a
     * recording that keeps different frames from its preview - a time-lapse keeps one in many -
     * has to be a use case with an effect of its own. The renderer is the caller's and runs on one
     * thread only, so the second stream comes to this thread rather than to a second one.</p>
     */
    private static final class Input {
        /** The texture the camera writes this stream into. */
        private final SurfaceTexture mTexture;
        /** The external texture {@link #mTexture} was made over, which frames are drawn from. */
        private final int mTextureName;
        /** The size the camera writes at, which is what says whether a frame is shown wide. */
        private Size mSize;

        private Input(@NonNull SurfaceTexture texture, int textureName, @NonNull Size size) {
            mTexture = texture;
            mTextureName = textureName;
            mSize = size;
        }
    }

    /** One still waiting for its frame, and where to draw it when it arrives. */
    private static final class Still {
        /** The surface the still is drawn into. */
        private final Surface mSurface;
        /** The surface's size in pixels. */
        private final Size mSize;
        /** How the frame is fitted to the surface. */
        private final GlMath.ScaleType mScaleType;
        /** Turns the still texture's matrix into the one the still is sampled with. */
        private final TextureTransform mTransform;
        /** Runs on the render thread once the still has been drawn. */
        private final Runnable mOnDrawn;
        /**
         * When the camera took the still, in nanoseconds on its clock, or 0 for the time the
         * frame landed on the still input with.
         */
        private final long mTimestampNanos;

        private Still(@NonNull Surface surface, @NonNull Size size,
                @NonNull GlMath.ScaleType scaleType, @NonNull TextureTransform transform,
                @NonNull Runnable onDrawn, long timestampNanos) {
            mSurface = surface;
            mSize = size;
            mScaleType = scaleType;
            mTransform = transform;
            mOnDrawn = onDrawn;
            mTimestampNanos = timestampNanos;
        }
    }

    /** The render thread's name, which a stack trace shows. */
    private final String mName;

    /**
     * Outputs by the key the caller added them under, in the order they were added.
     *
     * <p>Only ever read and written on the render thread, which is what makes a plain map safe
     * here: adding, removing and drawing are all posted to it.</p>
     */
    private final Map<Object, Output> mOutputs = new LinkedHashMap<>();

    /** Inputs besides the camera's main one, by key. Read and written on the render thread only. */
    private final Map<Object, Input> mInputs = new LinkedHashMap<>();

    /**
     * What frames are copied into, by {@link #addCopy}, each with where it is drawn. Read and
     * written on the render thread only.
     */
    private final Map<FrameCopy, Copy> mCopies = new LinkedHashMap<>();

    /**
     * How a copy samples the camera's texture: the frame as the camera wrote it, without the turn
     * and mirror it asks a view to apply.
     */
    private static final TextureTransform AS_WRITTEN = (surfaceTextureMatrix, into) ->
            System.arraycopy(GlMath.withoutCameraTransform(surfaceTextureMatrix), 0, into, 0, 16);

    /** The transform the camera's SurfaceTexture reported for the frame being drawn. */
    private final float[] mSurfaceTextureMatrix = GlMath.identity();
    /** The transform the current output samples the frame with, handed to the renderer. */
    private final float[] mTextureMatrix = GlMath.identity();

    /**
     * The size the camera writes frames at, which is what says whether a picture is shown wide
     * or tall. Null until the backend says, which leaves every output drawn as it is held.
     */
    @Nullable private volatile Size mInputSize;

    /** How the camera's frames are shown, set by the backend as the display turns. */
    @NonNull private volatile Shown mShown = Shown.AS_WRITTEN;

    /** What turns a {@link ShownCanvas} onto its output. Made with the context. */
    @Nullable private Texture2dProgram mCanvasProgram;

    /**
     * Whether an HLG camera stream may be drawn, which brings the context up in OpenGL ES 3.0.
     * Set before {@link #start}, and only for the library's own renderers.
     */
    private volatile boolean mHdrInputAllowed;
    /** Converts an HLG frame, or null where HLG is not drawn. Render thread only. */
    @Nullable private HdrInput mHdrInput;
    /** Shows a 10-bit HLG canvas on an SDR output. Made with {@link #mHdrInput}. */
    @Nullable private Texture2dProgram mToneMapProgram;
    /** Draws an HLG frame for {@link GlFrame#drawCameraFrame}. Made with {@link #mHdrInput}. */
    @Nullable private Texture2dProgram mHlgFrameProgram;
    /**
     * Whether an HLG stream is recorded in log: the encoder is shown the canvas encoded with
     * {@link LogCurve}, and every other output the same log through {@link LogCurve#look}.
     */
    private volatile boolean mLogEncoding;
    /** Encodes a 10-bit HLG canvas in log, for the encoder. Made with {@link #mHdrInput}. */
    @Nullable private Texture2dProgram mLogProgram;
    /**
     * Shows an SDR canvas on an HLG encoder, moved into HLG as a camera exposes its SDR stream
     * beside its HLG one: for a recording carried on to a camera that streams no HLG. Made with
     * {@link #mHdrInput}.
     */
    @Nullable private Texture2dProgram mSdrToHlgProgram;
    /** {@link #mSdrToHlgProgram}, then encoded in log, for a log recording. Likewise. */
    @Nullable private Texture2dProgram mSdrToLogProgram;
    /**
     * Shows a 10-bit HLG canvas on an SDR output as the log LUT shows the recording: encoded in
     * log, then looked up in the LUT. Made the first time a log recording draws.
     */
    @Nullable private Texture2dProgram mLogPreviewProgram;
    /** Uploads the log LUT for {@link #mLogPreviewProgram} and binds it. Render thread only. */
    @Nullable private LookShader mLogLookShader;
    /** Whether the thread came up able to draw an HLG stream. */
    private volatile boolean mHdrInputReady;
    /** Whether the thread came up able to draw that stream onto an HLG window as well. */
    private volatile boolean mHlgOutputReady;
    /**
     * The 2D texture the current preview frame was converted into, or 0 when the frame is SDR.
     * Render thread only.
     */
    private int mHlgFrameTexture;

    /** The render thread, or null while stopped. */
    @Nullable private HandlerThread mThread;
    /** Posts to the render thread, or null while stopped. */
    @Nullable private Handler mHandler;
    /** The EGL context, or null while stopped. */
    @Nullable private EglCore mEgl;
    /** Draws the camera's external texture, or null while stopped. */
    @Nullable private OesTextureProgram mProgram;
    /** What the camera writes preview frames into, or null while stopped. */
    @Nullable private SurfaceTexture mSurfaceTexture;
    /** The frame handed to the renderer, reused for every frame and output. */
    @Nullable private GlFrame mFrame;

    /**
     * A second input, for one frame at a time at a size of its own.
     *
     * <p>Here because a still is not a preview frame. A camera gives its full resolution only to
     * a capture request aimed at a high-resolution target, so an effect that drew the preview
     * stream into the photograph would quietly turn a twelve megapixel camera into a two
     * megapixel one. This is that target: the camera writes one full-size frame here, it goes
     * through the same renderer as every other frame, and the result is what gets saved.</p>
     *
     * <p>Null until {@link #createStillInput} is called, which is only when an effect is
     * running - a texture and a buffer the size of a photograph are not worth holding
     * otherwise.</p>
     */
    @Nullable private SurfaceTexture mStillTexture;
    /** The surface the camera writes a still into, wrapping {@link #mStillTexture}, or null. */
    @Nullable private Surface mStillSurface;
    /** The external texture behind {@link #mStillTexture}, or 0. */
    private int mStillTextureName;
    /** The size of the buffers {@link #mStillTexture} is given, or null. */
    @Nullable private Size mStillInputSize;

    /** The size the still input was made at, which is the size its frames arrive at. */
    @Nullable private Size mStillSize;

    /** What to do with the next frame to land on the still input, or null for nothing. */
    @Nullable private Still mPendingStill;

    /**
     * What to do with the next frame to arrive on the camera's own input, or null for nothing.
     *
     * <p>A still taken off the stream being drawn, for a camera whose session cannot be given a
     * second input - ARCore owns the session while it tracks.</p>
     */
    @Nullable private Still mPendingFrameStill;

    /** Who says what the camera's optics are, or null when nobody knows. */
    @Nullable private volatile GeometrySource mGeometrySource;

    /** The geometry of the frame being drawn. Render thread only. */
    private final FrameGeometry mGeometry = new FrameGeometry();

    /** The geometry of the still being drawn, which is a buffer of its own size. */
    private final FrameGeometry mStillGeometry = new FrameGeometry();

    /** Who fills the camera texture in place of a camera writing to it, or null. */
    @Nullable private ExternalCameraTexture mExternalTexture;

    /** Whether a {@link #requestFrame} is waiting to be drawn, so that requests coalesce. */
    private final AtomicBoolean mFrameRequested = new AtomicBoolean();
    /** The still that has landed but waits on its mask, or null. Render thread only. */
    @Nullable private MaskedStill mMaskedStill;
    /** What draws each frame, or null to draw the camera frame unchanged. */
    @Nullable private volatile FrameRenderer mRenderer;
    /** Who creates the camera texture, or null for one of this thread's own. */
    @Nullable private CameraTextureProvider mTextureProvider;
    /** The external texture the camera writes preview frames into, or 0. */
    private int mTextureName;
    /** Whether the thread is running, with its context up. */
    private volatile boolean mRunning;

    public FrameRenderThread(@NonNull String name) {
        mName = name;
    }

    /**
     * Who creates the texture the camera renders into. Must be set before {@link #start}, because
     * that is when the texture is made and a camera cannot be moved to another one afterwards.
     */
    public void setCameraTextureProvider(@Nullable CameraTextureProvider provider) {
        if (mRunning) {
            throw new IllegalStateException("The camera texture is created when the renderer starts");
        }
        mTextureProvider = provider;
    }

    /**
     * What draws each frame, or null to draw the camera frame and nothing else.
     *
     * <p>Set while the thread runs, the renderer is started in the context, and the one it
     * replaces stopped there, after the frames already queued and before the next. A renderer
     * makes its shaders and textures as it starts, so one only assigned would draw without them.
     * </p>
     */
    @AnyThread
    public void setFrameRenderer(@Nullable FrameRenderer renderer) {
        Handler handler = mHandler;
        if (handler == null) {
            mRenderer = renderer;
            return;
        }
        handler.post(() -> swapFrameRenderer(renderer));
    }

    /**
     * Runs on the render thread: stops the renderer drawing now, and starts the one given in its
     * place. One that throws while starting is stopped again, and the camera frame is drawn.
     */
    private void swapFrameRenderer(@Nullable FrameRenderer renderer) {
        FrameRenderer replaced = mRenderer;
        if (replaced == renderer) {
            return;
        }
        EglCore egl = mEgl;
        if (egl == null || mProgram == null) {
            // No context: the next start starts it, and nothing was started to stop.
            mRenderer = renderer;
            return;
        }
        // Drawn while the renderer it waits on is still up, rather than drawn without it.
        drawMaskedStillNow();
        egl.makeCurrent();
        mRenderer = null;
        if (replaced != null) {
            try {
                replaced.onRendererStopped();
            } catch (RuntimeException error) {
                Log.w(TAG, "A frame renderer threw on the way out", error);
            }
        }
        if (renderer == null) {
            return;
        }
        try {
            renderer.onRendererStarted();
            mRenderer = renderer;
        } catch (RuntimeException error) {
            Log.w(TAG, "A frame renderer threw starting, so the camera frame is drawn", error);
            try {
                renderer.onRendererStopped();
            } catch (RuntimeException stopError) {
                Log.w(TAG, "A frame renderer threw on the way out", stopError);
            }
        }
    }

    /** Who says what the camera's optics are, or null to leave a renderer without them. */
    public void setGeometrySource(@Nullable GeometrySource source) {
        mGeometrySource = source;
    }

    /**
     * Has someone else fill the camera texture, in place of a camera writing to a SurfaceTexture
     * this thread makes. Must be set before {@link #start}, and takes the place of a
     * {@link #setCameraTextureProvider texture provider}.
     */
    public void setExternalCameraTexture(@Nullable ExternalCameraTexture texture) {
        if (mRunning) {
            throw new IllegalStateException("The camera texture is created when the renderer starts");
        }
        mExternalTexture = texture;
    }

    /**
     * Draws the next frame of an {@link ExternalCameraTexture}, which its owner may now have.
     * Requests that arrive while one waits are the same request.
     */
    @AnyThread
    public void requestFrame() {
        Handler handler = mHandler;
        if (!mRunning || handler == null || !mFrameRequested.compareAndSet(false, true)) {
            return;
        }
        handler.post(() -> {
            mFrameRequested.set(false);
            drawExternalFrame();
        });
    }

    /**
     * Whether an HLG camera stream may be drawn, which a backend asks for only for an
     * {@link HdrFrameRenderer} on Android 14 and up. Must be set before {@link #start}, because
     * the context is made for it then.
     */
    public void setHdrInputAllowed(boolean allowed) {
        if (mRunning) {
            throw new IllegalStateException("The context is made when the renderer starts");
        }
        mHdrInputAllowed = allowed;
    }

    /** Whether {@link #setHdrInputAllowed} asked for an HLG stream to be drawable. */
    public boolean isHdrInputAllowed() {
        return mHdrInputAllowed;
    }

    /**
     * Records an HLG stream in log ({@link LogCurve}): encoder outputs are shown the canvas
     * encoded in log, and every other output the log through its LUT, so the preview shows what
     * the LUT makes of the recording. HLG windows other than encoders are not for a log
     * recording, which the backend shows on SDR outputs. Takes effect from the next frame.
     */
    @AnyThread
    public void setLogEncoding(boolean log) {
        mLogEncoding = log;
    }

    /** Whether {@link #setLogEncoding} asked for log. */
    @AnyThread
    public boolean isLogEncoding() {
        return mLogEncoding;
    }

    /**
     * Whether the thread came up able to draw an HLG camera stream: an OpenGL ES 3.0 context and a
     * GPU that samples raw Y'CbCr. Only then is the camera to stream HLG into it.
     */
    public boolean isHdrInputReady() {
        return mHdrInputReady;
    }

    /**
     * Whether the thread came up able to show an HLG stream on an HLG window, as well as to
     * draw it: EGL makes 10-bit windows in BT.2020 HLG here.
     */
    public boolean canDrawHlgOutput() {
        return mHlgOutputReady;
    }

    /**
     * Brings up the thread and the context.
     *
     * <p>Returns rather than throws, because a device whose driver will not give us a context is
     * a device the camera still has to work on: the caller's answer to false is to use the path
     * that does not go through GL.</p>
     *
     * @return whether the context, the shader and the texture all came up
     */
    public boolean start() {
        if (mRunning) {
            return true;
        }
        HandlerThread thread = new HandlerThread(mName);
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        mHandler = handler;
        CountDownLatch ready = new CountDownLatch(1);
        AtomicBoolean started = new AtomicBoolean();
        handler.post(() -> {
            started.set(initialize());
            ready.countDown();
        });
        try {
            if (!ready.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out starting the frame renderer");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "Interrupted starting the frame renderer", error);
        }
        if (!started.get()) {
            thread.quitSafely();
            mHandler = null;
            return false;
        }
        mThread = thread;
        mRunning = true;
        return true;
    }

    /**
     * The size the camera writes frames at, which is passed on to the input texture.
     *
     * <p>Kept as well as passed on, because a SurfaceTexture cannot be asked for it back and a
     * renderer drawing in the shape a picture is shown needs it.</p>
     */
    public void setInputBufferSize(@NonNull Size size) {
        mInputSize = size;
        SurfaceTexture texture = mSurfaceTexture;
        if (texture != null) {
            texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
        }
    }

    /**
     * How the camera's frames are shown, which is what a renderer's drawing is turned to match.
     *
     * <p>The same for every output, because the preview, the recording and the still all show
     * what the person framed. Called again whenever the display turns.</p>
     *
     * @param rotationDegrees how far the camera's buffer is turned clockwise to be shown
     * @param mirrored whether it is then shown mirrored left to right, as a front camera's is
     */
    public void setShownOrientation(@GlMath.Rotation int rotationDegrees, boolean mirrored) {
        mShown = new Shown(rotationDegrees, mirrored);
    }

    /** The texture the camera writes into. Null until {@link #start} has succeeded. */
    @Nullable
    public SurfaceTexture getInputSurfaceTexture() {
        return mSurfaceTexture;
    }

    /**
     * The surface a camera writes a full-size still into, created on first use.
     *
     * <p>Blocks until the render thread has made it, because the caller is building a capture
     * session around it and cannot be given it later. Returns null if the thread is not running
     * or will not make one.</p>
     *
     * @param size the size the camera will write, which is the size the still comes out
     */
    @Nullable
    public Surface createStillInput(@NonNull Size size) {
        Handler handler = mHandler;
        if (!mRunning || handler == null) {
            return null;
        }
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<Surface> created = new AtomicReference<>();
        handler.post(() -> {
            try {
                created.set(makeStillInput(size));
            } catch (RuntimeException | LinkageError error) {
                Log.w(TAG, "This device will not render stills through GL", error);
            } finally {
                ready.countDown();
            }
        });
        try {
            if (!ready.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out making a still input");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        return created.get();
    }

    /** Runs on the render thread. Replaces any previous still input, since its size may differ. */
    @Nullable
    private Surface makeStillInput(@NonNull Size size) {
        EglCore egl = mEgl;
        OesTextureProgram program = mProgram;
        if (egl == null || program == null) {
            return null;
        }
        egl.makeCurrent();
        releaseStillInput();
        mStillSize = size;
        mStillTextureName = program.createExternalTexture();
        SurfaceTexture texture = new SurfaceTexture(mStillTextureName);
        texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
        texture.setOnFrameAvailableListener(this::onStillAvailable, mHandler);
        mStillInputSize = size;
        mStillTexture = texture;
        mStillSurface = new Surface(texture);
        return mStillSurface;
    }

    /**
     * Draws the next frame to arrive on the still input into a surface, once.
     *
     * <p>Armed rather than drawn, because the frame has not been taken yet: the caller asks for
     * this and then tells the camera to capture, and the drawing happens when the frame
     * lands.</p>
     *
     * @param onDrawn called on the render thread once the frame has been drawn and presented
     * @return whether the request was armed
     */
    public boolean drawStillInto(@NonNull Surface surface, @NonNull Size size,
            @NonNull GlMath.ScaleType scaleType, @NonNull TextureTransform transform,
            @NonNull Runnable onDrawn) {
        return drawStillInto(surface, size, scaleType, transform, onDrawn, 0);
    }

    /**
     * {@link #drawStillInto}, for a still the camera took at a known time but that reaches the
     * still input later, drawn there from a decoded picture.
     *
     * @param timestampNanos when the camera took it, on the clock its preview frames carry
     */
    public boolean drawStillInto(@NonNull Surface surface, @NonNull Size size,
            @NonNull GlMath.ScaleType scaleType, @NonNull TextureTransform transform,
            @NonNull Runnable onDrawn, long timestampNanos) {
        Handler handler = mHandler;
        if (!mRunning || handler == null) {
            return false;
        }
        handler.post(() -> mPendingStill =
                new Still(surface, size, scaleType, transform, onDrawn, timestampNanos));
        return true;
    }

    /**
     * Draws the next frame to arrive on the camera's own input into a surface as well, once.
     *
     * <p>For a camera whose session cannot take a second input for a still, so the photograph
     * comes off the stream being drawn: at that stream's resolution, and with whatever the
     * renderer draws over it.</p>
     *
     * @param onDrawn called on the render thread once the frame has been drawn and presented
     * @return whether the request was armed
     */
    public boolean drawNextFrameInto(@NonNull Surface surface, @NonNull Size size,
            @NonNull GlMath.ScaleType scaleType, @NonNull TextureTransform transform,
            @NonNull Runnable onDrawn) {
        Handler handler = mHandler;
        if (!mRunning || handler == null) {
            return false;
        }
        handler.post(() -> mPendingFrameStill =
                new Still(surface, size, scaleType, transform, onDrawn, 0L /* the frame's own */));
        return true;
    }

    /** Stops waiting for a still, for a capture that failed before the camera wrote anything. */
    public void cancelStill() {
        post(() -> {
            mPendingStill = null;
            mPendingFrameStill = null;
        });
    }

    /** Runs on the render thread: a full-size frame has arrived for a still. */
    private void onStillAvailable(@NonNull SurfaceTexture texture) {
        EglCore egl = mEgl;
        Still still = mPendingStill;
        if (!mRunning || egl == null) {
            return;
        }
        try {
            // A still waiting on its mask is drawn now, from the frame still in the texture,
            // before the next one takes its place.
            drawMaskedStillNow();
            egl.makeCurrent();
            texture.updateTexImage();
            if (still == null) {
                // A frame nobody asked for, which happens when a capture is abandoned. It still
                // has to be consumed or the texture stays full and the next one never arrives.
                return;
            }
            mPendingStill = null;
            float[] stillMatrix = new float[16];
            texture.getTransformMatrix(stillMatrix);
            long timestampNanos = still.mTimestampNanos != 0
                    ? still.mTimestampNanos : texture.getTimestamp();
            drawWhenMasked(new MaskedStill(still, stillMatrix, timestampNanos,
                    SystemClock.uptimeMillis() + STILL_MASK_WAIT_MILLIS), false /* now */);
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Dropped a still frame", error);
            mPendingStill = null;
        }
    }

    /** A still that has landed on the still input and waits for the mask nearest to it. */
    private final class MaskedStill implements Runnable {
        /** Where it is drawn. */
        final Still mStill;
        /** The still texture's transform as the frame landed. */
        final float[] mMatrix;
        /** When the camera took it. */
        final long mTimestampNanos;
        /** When it is drawn with whatever mask there is, in uptime milliseconds. */
        final long mDeadline;

        MaskedStill(@NonNull Still still, @NonNull float[] matrix, long timestampNanos,
                long deadline) {
            mStill = still;
            mMatrix = matrix;
            mTimestampNanos = timestampNanos;
            mDeadline = deadline;
        }

        @Override
        public void run() {
            mMaskedStill = null;
            drawWhenMasked(this, false /* now */);
        }
    }

    /**
     * Draws a still once the renderer has the mask made nearest to it, or once
     * {@link #STILL_MASK_WAIT_MILLIS} have passed. A mask arrives some time after its frame, so
     * a still drawn on landing would take whichever mask came last: one made before the press,
     * or none at all while the model starts. The preview goes on drawing meanwhile.
     *
     * @param now draw it with whatever mask there is, as when another still or a stop needs the
     *     texture
     */
    private void drawWhenMasked(@NonNull MaskedStill waiting, boolean now) {
        Handler handler = mHandler;
        FrameRenderer renderer = mRenderer;
        if (!now && handler != null && awaitsAnalysis(renderer, waiting.mTimestampNanos)
                && SystemClock.uptimeMillis() < waiting.mDeadline) {
            mMaskedStill = waiting;
            handler.postDelayed(waiting, STILL_MASK_POLL_MILLIS);
            return;
        }
        if (mEgl == null) {
            waiting.mStill.mOnDrawn.run();
            return;
        }
        try {
            System.arraycopy(waiting.mMatrix, 0, mSurfaceTextureMatrix, 0,
                    waiting.mMatrix.length);
            fillGeometry(mStillGeometry, mStillSize);
            drawStill(waiting.mStill, waiting.mTimestampNanos, mStillTextureName,
                    mStillGeometry);
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Dropped a still frame", error);
        }
    }

    /** Draws the still waiting on its mask, if one is and its mask or its deadline has come. */
    private void drawMaskedStillIfReady() {
        MaskedStill waiting = mMaskedStill;
        FrameRenderer renderer = mRenderer;
        if (waiting == null || (awaitsAnalysis(renderer, waiting.mTimestampNanos)
                && SystemClock.uptimeMillis() < waiting.mDeadline)) {
            return;
        }
        drawMaskedStillNow();
    }

    /**
     * Whether a renderer is still waiting on the model's answer for a still taken at a time: a
     * background replacer's mask, or a face mask's faces.
     */
    private static boolean awaitsAnalysis(@Nullable FrameRenderer renderer, long timestampNanos) {
        if (renderer instanceof BackgroundReplacer) {
            return !((BackgroundReplacer) renderer).hasMaskFor(timestampNanos);
        }
        if (renderer instanceof FaceMask) {
            return !((FaceMask) renderer).hasFacesFor(timestampNanos);
        }
        if (renderer instanceof StillAwaiting) {
            return ((StillAwaiting) renderer).awaitsAnalysisFor(timestampNanos);
        }
        return false;
    }

    /** Draws the still waiting on its mask, if one is, with whatever mask is nearest now. */
    private void drawMaskedStillNow() {
        MaskedStill waiting = mMaskedStill;
        if (waiting == null) {
            return;
        }
        mMaskedStill = null;
        Handler handler = mHandler;
        if (handler != null) {
            handler.removeCallbacks(waiting);
        }
        drawWhenMasked(waiting, true /* now */);
    }

    /** Draws a still into its one output, through the renderer like any other frame. */
    private void drawStill(@NonNull Still still, long timestampNanos, int textureName,
            @NonNull FrameGeometry geometry) {
        EglCore egl = mEgl;
        GlFrame frame = mFrame;
        if (egl == null || frame == null) {
            return;
        }
        EGLSurface eglSurface = null;
        try {
            eglSurface = egl.createWindowSurface(still.mSurface);
            egl.makeCurrent(eglSurface);
            still.mTransform.onTextureTransform(mSurfaceTextureMatrix, mTextureMatrix);
            GLES20.glViewport(0, 0, still.mSize.getWidth(), still.mSize.getHeight());
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            int[] viewport = GlMath.viewport(still.mScaleType, still.mSize, still.mSize);
            FrameRenderer renderer = mRenderer instanceof RecordingInset ? null : mRenderer;
            // Only the still input's own frame can be an HLG still. A still drawn from the next
            // frame of the camera's input, as in AR, is drawn as that frame is.
            int hlgStill = Build.VERSION.SDK_INT >= 34 && textureName == mStillTextureName
                    ? convertHlgStill() : 0;
            if (hlgStill != 0 && Build.VERSION.SDK_INT >= 34) {
                drawHlgStill(still, hlgStill, renderer, frame, timestampNanos, viewport,
                        geometry);
            } else {
                frame.set(textureName, mTextureMatrix, mSurfaceTextureMatrix, geometry,
                        still.mSize.getWidth(), still.mSize.getHeight(), timestampNanos,
                        viewport);
                if (renderer == null || !renderer.onDrawFrame(frame)) {
                    frame.drawCameraFrame();
                }
            }
            egl.setPresentationTime(eglSurface, timestampNanos);
            egl.swapBuffers(eglSurface);
        } finally {
            if (eglSurface != null) {
                egl.releaseSurface(eglSurface);
            }
            // Told after the surface is released, so a caller that reads the result cannot race
            // the GL driver still holding it.
            still.mOnDrawn.run();
        }
    }

    /**
     * Converts the still in the still input, if it is HLG, returning the 2D texture it is now
     * in, or 0 for a still in any other colour space.
     *
     * <p>A still is asked for in 8 bits, but a camera may write the same HLG into it as into the
     * preview beside it, and say so in its dataspace: the Galaxy S25 Ultra does for every stream
     * whose format it chooses itself. Drawn as it is, that still would be brighter than the
     * preview it was taken from.</p>
     */
    @RequiresApi(34)
    private int convertHlgStill() {
        HdrInput input = mHdrInput;
        SurfaceTexture texture = mStillTexture;
        Size size = mStillInputSize;
        if (input == null || texture == null || size == null) {
            return 0;
        }
        int dataspace = texture.getDataSpace();
        if (HdrYuv.colorSpaceOf(dataspace) != HdrEglSurface.HLG) {
            return 0;
        }
        return input.convertStill(mStillTextureName, dataspace, size);
    }

    /**
     * Draws an HLG still as {@link #drawHlg} draws a preview frame: the renderer draws in HLG into
     * a 10-bit canvas the still's size, and the canvas is tone-mapped onto the still's surface,
     * which is current.
     */
    @RequiresApi(34)
    private void drawHlgStill(@NonNull Still still, int hlgStill,
            @Nullable FrameRenderer renderer, @NonNull GlFrame frame, long timestampNanos,
            @NonNull int[] viewport, @NonNull FrameGeometry geometry) {
        Texture2dProgram toneMap = mToneMapProgram;
        if (toneMap == null) {
            return;
        }
        ShownCanvas canvas = new ShownCanvas(true /* tenBit */);
        try {
            canvas.bind(still.mSize);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            frame.setHlg(hlgStill, mTextureMatrix, mSurfaceTextureMatrix, geometry,
                    still.mSize.getWidth(), still.mSize.getHeight(), timestampNanos, viewport);
            if (!(renderer instanceof HdrFrameRenderer) || !renderer.onDrawFrame(frame)) {
                frame.drawCameraFrame();
            }
            canvas.unbind();
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            toneMap.draw(canvas.getTexture(), GlMath.identity(),
                    new int[] {0, 0, still.mSize.getWidth(), still.mSize.getHeight()});
        } finally {
            canvas.release();
            HdrInput input = mHdrInput;
            if (input != null) {
                input.releaseStill();
            }
        }
    }

    private void releaseStillInput() {
        // Drawn from the texture about to go, rather than lost with it.
        drawMaskedStillNow();
        mPendingStill = null;
        mStillSize = null;
        if (mStillSurface != null) {
            mStillSurface.release();
            mStillSurface = null;
        }
        if (mStillTexture != null) {
            mStillTexture.setOnFrameAvailableListener(null);
            mStillTexture.release();
            mStillTexture = null;
        }
        if (mStillTextureName != 0 && mProgram != null) {
            mProgram.deleteTexture(mStillTextureName);
        }
        mStillTextureName = 0;
        mStillInputSize = null;
    }

    /**
     * Adds a surface to draw every frame into, replacing any output under the same key.
     *
     * @param key identifies this output for {@link #removeOutput}; the caller's own object
     * @param frameSize the size the frame has once {@code transform} has been applied to it, which
     *     is what decides where {@code scaleType} places it. A backend whose transform already
     *     fits the frame to the output passes the output's own size.
     */
    public void addOutput(@NonNull Object key, @NonNull Surface surface, @NonNull Size size,
            @NonNull Size frameSize, @NonNull GlMath.ScaleType scaleType,
            @NonNull TextureTransform transform) {
        addOutput(key, surface, size, frameSize, scaleType, transform, HdrEglSurface.NONE);
    }

    /**
     * {@link #addOutput}, in a colour space: {@link HdrEglSurface#HLG} for a window shown in HDR,
     * which is shown the HLG frames as they are drawn where {@link #canDrawHlgOutput} says it can
     * be, and is tone-mapped otherwise, as an SDR output is. An HLG window is shown only HLG
     * frames, so it is for a camera streaming HLG into this thread.
     *
     * @throws IllegalArgumentException for a colour space other than SDR's or HLG
     */
    public void addOutput(@NonNull Object key, @NonNull Surface surface, @NonNull Size size,
            @NonNull Size frameSize, @NonNull GlMath.ScaleType scaleType,
            @NonNull TextureTransform transform, @HdrEglSurface.ColorSpace int colorSpace) {
        if (colorSpace == HdrEglSurface.PQ) {
            throw new IllegalArgumentException("An output is SDR or HLG");
        }
        putOutput(key, new Output(surface, size, frameSize, scaleType, transform, false, null,
                colorSpace == HdrEglSurface.HLG && mHlgOutputReady, null, null));
    }

    /**
     * Adds an encoder's input surface to draw every frame into, filling it.
     *
     * <p>Separate from {@link #addOutput} because an encoder reads the presentation time of every
     * frame as when it happened, against its audio, so the time has to be on the encoder's
     * clock.</p>
     *
     * @param key identifies this output for {@link #removeOutput}; the caller's own object
     * @param rotationDegrees how far the camera's buffer is turned clockwise to show this
     *     recording, fixed for its length because the file is tagged once
     * @param mirrored whether the recording is then shown mirrored left to right
     */
    public void addEncoderOutput(@NonNull Object key, @NonNull Surface surface,
            @NonNull Size size, @NonNull TextureTransform transform,
            @GlMath.Rotation int rotationDegrees, boolean mirrored) {
        addEncoderOutput(key, surface, size, transform, rotationDegrees, mirrored,
                HdrEglSurface.NONE);
    }

    /**
     * {@link #addEncoderOutput}, in a colour space: {@link HdrEglSurface#HLG} for an encoder
     * writing HLG, which is drawn the HLG frames as they are where {@link #canDrawHlgOutput}
     * says it can be, and the frames tone-mapped otherwise, as an SDR encoder is. Like an HLG
     * window it is drawn only HLG frames.
     *
     * @throws IllegalArgumentException for a colour space other than SDR's or HLG
     */
    public void addEncoderOutput(@NonNull Object key, @NonNull Surface surface,
            @NonNull Size size, @NonNull TextureTransform transform,
            @GlMath.Rotation int rotationDegrees, boolean mirrored,
            @HdrEglSurface.ColorSpace int colorSpace) {
        addEncoderOutput(key, surface, size, transform, rotationDegrees, mirrored, colorSpace,
                null);
    }

    /**
     * {@link #addEncoderOutput} in a colour space, keeping the frames a time-lapse keeps and
     * stamping them when they play.
     *
     * @param key identifies this output for {@link #removeOutput}; the caller's own object
     * @param rotationDegrees how far the camera's buffer is turned clockwise to show this
     *     recording, fixed for its length because the file is tagged once
     * @param mirrored whether the recording is then shown mirrored left to right
     * @param colorSpace {@link HdrEglSurface#NONE} for SDR, or {@link HdrEglSurface#HLG} for an
     *     encoder writing HLG
     * @param timeLapse which frames to keep and when they play, or null to keep every frame as it
     *     was taken
     * @throws IllegalArgumentException for a colour space other than SDR's or HLG
     */
    public void addEncoderOutput(@NonNull Object key, @NonNull Surface surface,
            @NonNull Size size, @NonNull TextureTransform transform,
            @GlMath.Rotation int rotationDegrees, boolean mirrored,
            @HdrEglSurface.ColorSpace int colorSpace, @Nullable TimeLapse timeLapse) {
        addEncoderOutput(key, surface, size, transform, rotationDegrees, mirrored, colorSpace,
                timeLapse, null);
    }

    /**
     * {@link #addEncoderOutput} with a time-lapse, which also says when the camera's first frame
     * reaches the encoder: an encoder that started before then would record sound alone until
     * it did.
     *
     * @param onFirstFrame called once on the render thread, as the first frame is drawn into the
     *     encoder, or null
     * @throws IllegalArgumentException for a colour space other than SDR's or HLG
     */
    public void addEncoderOutput(@NonNull Object key, @NonNull Surface surface,
            @NonNull Size size, @NonNull TextureTransform transform,
            @GlMath.Rotation int rotationDegrees, boolean mirrored,
            @HdrEglSurface.ColorSpace int colorSpace, @Nullable TimeLapse timeLapse,
            @Nullable Runnable onFirstFrame) {
        if (colorSpace == HdrEglSurface.PQ) {
            throw new IllegalArgumentException("An output is SDR or HLG");
        }
        Output output = new Output(surface, size, size, GlMath.ScaleType.FILL_CENTER, transform,
                true, new Shown(rotationDegrees, mirrored),
                colorSpace == HdrEglSurface.HLG && mHlgOutputReady, null, timeLapse);
        output.mOnFirstFrame = onFirstFrame;
        putOutput(key, output);
    }

    /**
     * Draws an encoder output added with {@link #addEncoderOutput} from another camera's frames,
     * for a recording carried on through a lens switch. The output keeps its surface, its size
     * and its time-lapse, so the encoder never sees the switch except as a gap; only how each
     * frame is drawn into it changes.
     *
     * <p>The new camera's first frame decides again which clock its timestamps are on, and a
     * frame stamped before the last one the encoder was given is dropped.</p>
     *
     * @param key the key the output was added under
     * @param transform turns the new camera's texture matrix into the one the output samples
     *     with, which turns its frames into the file's orientation
     * @param rotationDegrees how far the new camera's buffer is turned clockwise to be shown
     * @param mirrored whether the new camera's frame is then shown mirrored left to right
     */
    @AnyThread
    public void carryEncoderOutput(@NonNull Object key, @NonNull TextureTransform transform,
            @GlMath.Rotation int rotationDegrees, boolean mirrored) {
        post(() -> {
            Output output = mOutputs.get(key);
            if (output == null || !output.mEncoder) {
                Log.w(TAG, "No recording to carry on to another camera");
                return;
            }
            output.mTransform = transform;
            output.mShown = new Shown(rotationDegrees, mirrored);
            output.mRealtimeClock = null;
        });
    }

    /**
     * Adds a surface to draw the frames of one input into: every frame, or the frames a
     * time-lapse keeps, stamped when they play.
     *
     * <p>The stamps stay on the clock the camera took the frames on, because the surface is a
     * stage in somebody else's pipeline that decides for itself which clock that is.</p>
     *
     * @param key identifies this output for {@link #removeOutput}; the caller's own object
     * @param inputKey the key the input was added under with {@link #addInput}
     * @param size the output's size, which the transform fills
     * @param timeLapse which frames to keep and when they play, or null to keep every frame as it
     *     was taken
     */
    public void addStreamOutput(@NonNull Object key, @NonNull Object inputKey,
            @NonNull Surface surface, @NonNull Size size, @NonNull TextureTransform transform,
            @Nullable TimeLapse timeLapse) {
        putOutput(key, new Output(surface, size, size, GlMath.ScaleType.FILL_CENTER, transform,
                false, null, false, inputKey, timeLapse));
    }

    /**
     * Copies every frame of an input into a surface as the camera wrote it - in the sensor's
     * orientation and unmirrored, as a camera's own reader gets it - with nothing the renderer
     * draws: for something that reads the frames, as analysis does. The surface is asked for once
     * the frames' size is known, and again when it changes. A frame the camera streams in HLG is
     * left out, since it would be copied with the wrong colours.
     *
     * @param inputKey the key the input to copy was added under with {@link #addInput}, or null
     *     for the camera's main input
     */
    @AnyThread
    public void addCopy(@NonNull FrameCopy copy, @Nullable Object inputKey) {
        post(() -> {
            Copy replaced = mCopies.remove(copy);
            if (replaced != null) {
                releaseOutput(replaced.mOutput);
            }
            mCopies.put(copy, new Copy(inputKey));
        });
    }

    /**
     * Stops copying frames into what {@link #addCopy} was given, which is then told through
     * {@link FrameCopy#onCopyEnded}: at once if the thread isn't running, and otherwise on it, once
     * nothing more is drawn into its surface.
     */
    @AnyThread
    public void removeCopy(@NonNull FrameCopy copy) {
        Handler handler = mHandler;
        if (handler == null || !handler.post(() -> {
            Copy removed = mCopies.remove(copy);
            if (removed != null) {
                releaseOutput(removed.mOutput);
            }
            copy.onCopyEnded();
        })) {
            copy.onCopyEnded();
        }
    }

    /**
     * Adds a camera stream besides the main one, whose frames are drawn only into the outputs
     * added for it.
     *
     * <p>Blocks until the render thread has made it, because the caller is answering a camera
     * that wants somewhere to write. Asked again under the same key, the input is kept and only
     * resized, since the camera may still be writing into the surface it was given.</p>
     *
     * @param key identifies this input for {@link #addStreamOutput} and {@link #removeInput}
     * @param size the size the camera will write at
     * @return the texture to give the camera, or null if the thread is not running or will not
     *     make one
     */
    @Nullable
    public SurfaceTexture addInput(@NonNull Object key, @NonNull Size size) {
        Handler handler = mHandler;
        if (!mRunning || handler == null) {
            return null;
        }
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<SurfaceTexture> created = new AtomicReference<>();
        handler.post(() -> {
            try {
                created.set(makeInput(key, size));
            } catch (RuntimeException | LinkageError error) {
                Log.w(TAG, "This device will not render a second stream through GL", error);
            } finally {
                ready.countDown();
            }
        });
        try {
            if (!ready.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out making an input");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        return created.get();
    }

    /** Runs on the render thread. */
    @Nullable
    private SurfaceTexture makeInput(@NonNull Object key, @NonNull Size size) {
        EglCore egl = mEgl;
        OesTextureProgram program = mProgram;
        if (!mRunning || egl == null || program == null) {
            return null;
        }
        Input input = mInputs.get(key);
        if (input != null) {
            input.mSize = size;
            input.mTexture.setDefaultBufferSize(size.getWidth(), size.getHeight());
            return input.mTexture;
        }
        egl.makeCurrent();
        int textureName = program.createExternalTexture();
        SurfaceTexture texture = new SurfaceTexture(textureName);
        texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
        texture.setOnFrameAvailableListener(this::onInputFrameAvailable, mHandler);
        mInputs.put(key, new Input(texture, textureName, size));
        return texture;
    }

    /**
     * Lets go of an input added with {@link #addInput}. Its outputs are not drawn again, but stay
     * until they are removed, because they belong to whoever added them.
     */
    public void removeInput(@NonNull Object key) {
        post(() -> releaseInput(mInputs.remove(key)));
    }

    /** Runs on the render thread. */
    private void releaseInput(@Nullable Input input) {
        if (input == null) {
            return;
        }
        input.mTexture.setOnFrameAvailableListener(null);
        input.mTexture.release();
        if (mEgl != null && mProgram != null) {
            mEgl.makeCurrent();
            mProgram.deleteTexture(input.mTextureName);
        }
    }

    private void putOutput(@NonNull Object key, @NonNull Output output) {
        post(() -> {
            releaseOutput(mOutputs.remove(key));
            mOutputs.put(key, output);
        });
    }

    /** Stops drawing into the surface added under this key and lets go of it. */
    public void removeOutput(@NonNull Object key) {
        post(() -> releaseOutput(mOutputs.remove(key)));
    }

    /**
     * Stops the renderer and lets it go, leaving the thread, the context and the camera's texture
     * up: frames are drawn unchanged from then on.
     *
     * <p>Blocks until {@link FrameRenderer#onRendererStopped} has returned, so that the same
     * renderer can be started on another thread next. A renderer keeps what it made in fields,
     * and stopping it after another thread had started it would throw away what that thread
     * made. Work posted before this, such as outputs being removed, has run by then too.</p>
     */
    public void stopFrameRenderer() {
        Handler handler = mHandler;
        if (handler == null) {
            return;
        }
        CountDownLatch stopped = new CountDownLatch(1);
        handler.post(() -> {
            try {
                // Drawn while the renderer is still up, rather than lost or drawn without it.
                drawMaskedStillNow();
                FrameRenderer renderer = mRenderer;
                mRenderer = null;
                EglCore egl = mEgl;
                if (renderer != null && egl != null && mProgram != null) {
                    egl.makeCurrent();
                    renderer.onRendererStopped();
                }
            } catch (RuntimeException error) {
                Log.w(TAG, "A frame renderer threw on the way out", error);
            } finally {
                stopped.countDown();
            }
        });
        try {
            if (!stopped.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out stopping the frame renderer");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "Interrupted stopping the frame renderer", error);
        }
    }

    /**
     * Shuts the thread down and gives the context, the texture and every output back.
     *
     * <p>Blocks until the GL thread has finished, because what comes next is usually the camera
     * releasing the surfaces this thread is drawing into.</p>
     */
    public void stop() {
        HandlerThread thread = mThread;
        Handler handler = mHandler;
        if (thread == null || handler == null) {
            return;
        }
        mRunning = false;
        CountDownLatch stopped = new CountDownLatch(1);
        handler.post(() -> {
            try {
                releaseGl();
            } finally {
                stopped.countDown();
            }
        });
        try {
            if (!stopped.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out stopping the frame renderer");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "Interrupted stopping the frame renderer", error);
        }
        thread.quitSafely();
        mThread = null;
        mHandler = null;
    }

    /** The render thread's handler, for a test to wait on, or null while stopped. */
    @VisibleForTesting
    @Nullable
    public Handler getHandler() {
        return mHandler;
    }

    private void post(@NonNull Runnable work) {
        Handler handler = mHandler;
        if (handler == null) {
            Log.w(TAG, "The frame renderer is not running");
            return;
        }
        handler.post(work);
    }

    /** Runs on the render thread. Everything it creates is released by {@link #releaseGl}. */
    private boolean initialize() {
        try {
            EglCore egl = createEgl();
            mEgl = egl;
            // A GLES call without a current context does nothing and reports nothing, so the
            // context is made current against the offscreen surface before the program and the
            // texture are created - there is no output surface to make current against yet.
            egl.makeCurrent();
            OesTextureProgram program = new OesTextureProgram();
            mProgram = program;
            mCanvasProgram = new Texture2dProgram();
            mFrame = new GlFrame(program);
            startHdrInput(egl);
            CameraTextureProvider provider = mTextureProvider;
            ExternalCameraTexture external = mExternalTexture;
            if (external != null) {
                // Filled by its owner, so a SurfaceTexture of this thread's over the same name
                // would be a second consumer of one texture.
                mTextureName = external.onCreateCameraTexture();
            } else {
                mTextureName = provider == null
                        ? program.createExternalTexture() : provider.onCreateCameraTexture();
                SurfaceTexture texture = new SurfaceTexture(mTextureName);
                texture.setOnFrameAvailableListener(this::onFrameAvailable, mHandler);
                mSurfaceTexture = texture;
            }
            FrameRenderer renderer = mRenderer;
            if (renderer != null) {
                renderer.onRendererStarted();
            }
            return true;
        } catch (RuntimeException | LinkageError error) {
            Log.e(TAG, "This device will not render camera frames through GL", error);
            releaseGl();
            return false;
        }
    }

    /**
     * The context: OpenGL ES 3.0 where an HLG stream may be drawn and the device has a config for
     * it, and otherwise the OpenGL ES 2.0 one every effect has always drawn in.
     */
    @NonNull
    private EglCore createEgl() {
        if (mHdrInputAllowed && Build.VERSION.SDK_INT >= 34) {
            try {
                return new EglCore(EglCore.GLES_VERSION_HDR);
            } catch (RuntimeException error) {
                Log.w(TAG, "No OpenGL ES 3.0 context here, so HDR is not drawn", error);
            }
        }
        return new EglCore();
    }

    /** Builds what draws an HLG stream, where the context and the GPU can. */
    private void startHdrInput(@NonNull EglCore egl) {
        if (!mHdrInputAllowed || Build.VERSION.SDK_INT < 34) {
            return;
        }
        try {
            HdrInput input = HdrInput.create(egl.getGlesVersion());
            if (input == null) {
                Log.d(TAG, "This GPU cannot sample HLG frames, so HDR is not drawn");
                return;
            }
            mHdrInput = input;
            // Asked once here rather than found out on every frame: a driver that will not draw
            // into 10 bits leaves the camera streaming SDR, as before.
            ShownCanvas probe = new ShownCanvas(true /* tenBit */);
            try {
                probe.bind(new Size(2, 2));
                probe.unbind();
            } finally {
                probe.release();
            }
            mToneMapProgram = new Texture2dProgram(TONE_MAP_SHADER);
            mLogProgram = new Texture2dProgram(LOG_SHADER);
            mSdrToHlgProgram = new Texture2dProgram(SDR_TO_HLG_SHADER);
            mSdrToLogProgram = new Texture2dProgram(SDR_TO_LOG_SHADER);
            mHlgFrameProgram = new Texture2dProgram();
            if (mFrame != null) {
                mFrame.setProgram2d(mHlgFrameProgram);
            }
            mHdrInputReady = true;
            mHlgOutputReady = egl.canDrawHlgWindows();
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to build the HDR input, so HDR is not drawn", error);
            releaseHdrInput();
        }
    }

    /** Shows a 10-bit HLG canvas on an SDR output. */
    @VisibleForTesting
    static final String TONE_MAP_SHADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform sampler2D uTexture;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + HdrToneMap.TO_SDR
            + "void main() {\n"
            + "  gl_FragColor = vec4(hlgToSdr(texture2D(uTexture, vTextureCoordinate).rgb), 1.0);\n"
            + "}\n";

    /** Encodes an HLG canvas in log, as a log recording's encoder is shown it. */
    static final String LOG_SHADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform sampler2D uTexture;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + LogCurve.TO_LOG
            + "void main() {\n"
            + "  gl_FragColor = vec4(hlgToLog(texture2D(uTexture, vTextureCoordinate).rgb), 1.0);\n"
            + "}\n";

    /**
     * Moves an SDR canvas into HLG for an HLG encoder: SDR's white lands where the camera's own
     * HLG stream puts it ({@link HdrToneMap#SDR_WHITE}), so a stretch from a camera that streams
     * no HLG looks in the file as it would have in SDR.
     */
    @VisibleForTesting
    static final String SDR_TO_HLG_SHADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform sampler2D uTexture;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + HdrToneMap.EXTENDED_SRGB
            + "void main() {\n"
            + "  gl_FragColor = vec4(extendedSrgbToHlg("
            + "texture2D(uTexture, vTextureCoordinate).rgb), 1.0);\n"
            + "}\n";

    /** {@link #SDR_TO_HLG_SHADER}, then encoded in log, as a log recording's encoder is. */
    @VisibleForTesting
    static final String SDR_TO_LOG_SHADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform sampler2D uTexture;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + LogCurve.TO_LOG
            + "void main() {\n"
            + "  gl_FragColor = vec4(hlgToLog(extendedSrgbToHlg("
            + "texture2D(uTexture, vTextureCoordinate).rgb)), 1.0);\n"
            + "}\n";

    /**
     * Shows an HLG canvas as a log recording's LUT shows it: encoded in log, then looked up in
     * the LUT, which {@link LookShader} binds.
     */
    static final String LOG_PREVIEW_SHADER =
            LookShader.PRECISION
            + "uniform sampler2D uTexture;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + LogCurve.TO_LOG
            + LookShader.FUNCTIONS
            + "void main() {\n"
            + "  vec3 encoded = hlgToLog(texture2D(uTexture, vTextureCoordinate).rgb);\n"
            + "  gl_FragColor = vec4(lookUpTable(encoded), 1.0);\n"
            + "}\n";

    /**
     * The program that shows an HLG canvas on an SDR output: through the log LUT while
     * {@link #mLogEncoding}, and otherwise tone-mapped. Null where neither can be made.
     */
    @Nullable
    private Texture2dProgram sdrProgram() {
        if (!mLogEncoding) {
            return mToneMapProgram;
        }
        if (mLogPreviewProgram == null) {
            try {
                Look look = LogCurve.look();
                LookShader shader = new LookShader();
                mLogPreviewProgram = new Texture2dProgram(LOG_PREVIEW_SHADER,
                        new Texture2dProgram.Uniforms() {
                            @Override
                            public void start(int program) {
                                shader.start(program);
                            }

                            @Override
                            public void bind() {
                                // No highlight map, so no halation: only the LUT is drawn.
                                shader.bind(look, 1, 2, 0, 1, 1, 0f);
                            }
                        });
                mLogLookShader = shader;
            } catch (RuntimeException error) {
                Log.w(TAG, "The log LUT can't be drawn here, so the preview is tone-mapped",
                        error);
                mLogEncoding = false;
                return mToneMapProgram;
            }
        }
        return mLogPreviewProgram;
    }

    /**
     * Converts the preview frame just consumed, if it is HLG, setting {@link #mHlgFrameTexture}.
     * A frame in any other colour space is drawn as it always has been.
     */
    private void convertHlgFrame(@NonNull SurfaceTexture texture) {
        mHlgFrameTexture = 0;
        HdrInput input = mHdrInput;
        Size size = mInputSize;
        if (input == null || size == null || Build.VERSION.SDK_INT < 34) {
            return;
        }
        int dataspace = texture.getDataSpace();
        if (HdrYuv.colorSpaceOf(dataspace) != HdrEglSurface.HLG) {
            return;
        }
        mHlgFrameTexture = input.convert(mTextureName, dataspace, size);
    }

    /** Runs on the render thread, because that is the handler the SurfaceTexture was given. */
    private void onFrameAvailable(@NonNull SurfaceTexture texture) {
        EglCore egl = mEgl;
        if (!mRunning || egl == null) {
            return;
        }
        try {
            // A still whose mask has come in goes ahead of the preview, rather than behind every
            // frame queued since it began to wait.
            drawMaskedStillIfReady();
            // Consuming a frame is a GL operation on the texture, so it needs a current context
            // even though nothing is being drawn yet.
            egl.makeCurrent();
            CameraTextureProvider provider = mTextureProvider;
            boolean advanced = provider != null && provider.onCameraFrameAvailable(texture);
            if (!advanced) {
                texture.updateTexImage();
            }
            texture.getTransformMatrix(mSurfaceTextureMatrix);
            convertHlgFrame(texture);
            drawFrame(texture.getTimestamp());
        } catch (RuntimeException | LinkageError error) {
            // One bad frame is not worth tearing the camera down for: the next one usually works,
            // and a surface that has genuinely gone is caught per output below.
            Log.w(TAG, "Dropped a camera frame", error);
        }
    }

    /** Runs on the render thread: an {@link ExternalCameraTexture} may have a new frame. */
    private void drawExternalFrame() {
        EglCore egl = mEgl;
        ExternalCameraTexture external = mExternalTexture;
        if (!mRunning || egl == null || external == null) {
            return;
        }
        try {
            egl.makeCurrent();
            if (!external.advance()) {
                // Nothing new, which happens before its owner starts, as it stops, and when it
                // was told of a frame before the frame itself arrived.
                return;
            }
            external.getTransformMatrix(mSurfaceTextureMatrix);
            // What ARCore writes is never HLG, so no frame converted from before is drawn.
            mHlgFrameTexture = 0;
            drawFrame(external.getTimestampNanos());
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Dropped a camera frame", error);
        }
    }

    /** Runs on the render thread: a frame has arrived on an input added with {@link #addInput}. */
    private void onInputFrameAvailable(@NonNull SurfaceTexture texture) {
        EglCore egl = mEgl;
        if (!mRunning || egl == null) {
            return;
        }
        Object key = null;
        Input input = null;
        for (Map.Entry<Object, Input> entry : mInputs.entrySet()) {
            if (entry.getValue().mTexture == texture) {
                key = entry.getKey();
                input = entry.getValue();
            }
        }
        if (input == null) {
            return;
        }
        try {
            egl.makeCurrent();
            texture.updateTexImage();
            texture.getTransformMatrix(mSurfaceTextureMatrix);
            long timestampNanos = texture.getTimestamp();
            for (Output output : mOutputs.values()) {
                if (key.equals(output.mInputKey)) {
                    drawInto(output, input.mTextureName, input.mSize, timestampNanos);
                }
            }
            drawCopies(key, input.mTextureName, input.mSize, timestampNanos);
        } catch (RuntimeException | LinkageError error) {
            Log.w(TAG, "Dropped a camera frame", error);
        }
    }

    /**
     * Draws the frame now on the camera texture into every output that draws the camera's own
     * input, and any still waiting for that frame.
     */
    private void drawFrame(long timestampNanos) {
        fillGeometry(mGeometry, mInputSize);
        for (Output output : mOutputs.values()) {
            if (output.mInputKey == null) {
                drawInto(output, mTextureName, mInputSize, timestampNanos);
            }
        }
        drawCopies(null, mTextureName, mInputSize, timestampNanos);
        Still frameStill = mPendingFrameStill;
        if (frameStill != null) {
            mPendingFrameStill = null;
            drawStill(frameStill, timestampNanos, mTextureName, mGeometry);
        }
    }

    /**
     * Copies the frame into every copy of the input it arrived on, asking a copy for a new surface
     * where the frame's size has changed.
     *
     * @param inputKey the key of the input the frame arrived on, or null for the main input
     * @param inputSize the size that input is written at, or null where nobody has said, in which
     *     case nothing is copied
     */
    private void drawCopies(@Nullable Object inputKey, int textureName, @Nullable Size inputSize,
            long timestampNanos) {
        if (inputSize == null) {
            return;
        }
        for (Map.Entry<FrameCopy, Copy> entry : mCopies.entrySet()) {
            Copy copy = entry.getValue();
            if (inputKey == null ? copy.mInputKey != null : !inputKey.equals(copy.mInputKey)) {
                continue;
            }
            if (!inputSize.equals(copy.mFrameSize)) {
                copy.mFrameSize = inputSize;
                releaseOutput(copy.mOutput);
                copy.mOutput = null;
                FrameCopy.Target target = entry.getKey().onFrameSize(inputSize);
                if (target != null) {
                    copy.mOutput = new Output(target.surface, target.size, target.size,
                            GlMath.ScaleType.FILL_CENTER, AS_WRITTEN, false, null, false,
                            inputKey, null, true);
                }
            }
            if (copy.mOutput != null) {
                drawInto(copy.mOutput, textureName, inputSize, timestampNanos);
            }
        }
    }

    /**
     * @param textureName the texture of the input the frame arrived on
     * @param inputSize the size that input is written at, or null where nobody has said
     */
    private void drawInto(@NonNull Output output, int textureName, @Nullable Size inputSize,
            long timestampNanos) {
        EglCore egl = mEgl;
        GlFrame frame = mFrame;
        if (egl == null || frame == null || output.mFailed) {
            return;
        }
        long presentationNanos = presentationTime(output, timestampNanos);
        if (presentationNanos == TimeLapse.SKIP) {
            return;
        }
        if (output.mEncoder) {
            if (presentationNanos < output.mLastPresentationNanos) {
                // A muxer refuses a frame stamped before the last, and a camera taken on through
                // a lens switch could stamp one: the recording would end there.
                return;
            }
            output.mLastPresentationNanos = presentationNanos;
            Runnable onFirstFrame = output.mOnFirstFrame;
            if (onFirstFrame != null) {
                output.mOnFirstFrame = null;
                onFirstFrame.run();
            }
        }
        try {
            boolean created = false;
            if (output.mEglSurface == null) {
                output.mEglSurface = createSurface(egl, output);
                created = true;
            }
            // An encoder, or a copy's reader, that falls behind loses frames rather than stalling
            // this thread, which would stop the preview and leave the camera waiting on its
            // buffers. The frames it
            // does get keep their own times, so a lost frame is a gap in the recording. Set with
            // the window current in the context that draws into it: the HLG one for an HLG window.
            if (created && (output.mEncoder || output.mPlain)) {
                if (output.mHlg) {
                    egl.makeCurrentHlg(output.mEglSurface);
                } else {
                    egl.makeCurrent(output.mEglSurface);
                }
                if (!egl.dropFramesTheReaderHasNotTaken()) {
                    Log.w(TAG, "An encoder that falls behind will hold up the renderer");
                }
            }
            if (output.mPlain) {
                drawPlain(egl, output, frame, textureName, timestampNanos, presentationNanos);
                return;
            }
            FrameRenderer renderer = mRenderer;
            if (output.mHlg) {
                if (mHlgFrameTexture == 0) {
                    // An SDR frame. An HLG encoder is drawn it moved into HLG: a recording carried
                    // on to a camera that streams no HLG goes on in SDR's range. An HLG window
                    // keeps the frame before, as this is one still queued from before the camera
                    // streamed HLG, and it shows HLG again a frame later.
                    if (output.mEncoder && output.mInputKey == null) {
                        egl.makeCurrent();
                        output.mTransform.onTextureTransform(mSurfaceTextureMatrix, mTextureMatrix);
                        if (drawSdrOnHlg(output, renderer, frame, textureName, timestampNanos)) {
                            egl.setPresentationTime(output.mEglSurface, presentationNanos);
                            egl.swapBuffers(output.mEglSurface);
                        }
                    }
                    return;
                }
                // Drawn in the context everything else is, and only shown in the HLG one.
                egl.makeCurrent();
                output.mTransform.onTextureTransform(mSurfaceTextureMatrix, mTextureMatrix);
                drawHlg(output, renderer, frame, timestampNanos);
                egl.setPresentationTime(output.mEglSurface, presentationNanos);
                egl.swapBuffers(output.mEglSurface);
                return;
            }
            egl.makeCurrent(output.mEglSurface);
            output.mTransform.onTextureTransform(mSurfaceTextureMatrix, mTextureMatrix);
            // Only the camera's main stream is converted from HLG; a second one is drawn as SDR.
            if (output.mInputKey == null && mHlgFrameTexture != 0) {
                drawHlg(output, renderer, frame, timestampNanos);
            } else if (renderer == null || !drawThroughCanvas(
                    output, renderer, frame, textureName, inputSize, timestampNanos)) {
                // Cleared because a frame that does not cover the output - and under FIT_CENTER
                // none of them do - would otherwise show whatever the last frame left behind.
                GLES20.glViewport(0, 0, output.mSize.getWidth(), output.mSize.getHeight());
                GLES20.glClearColor(0f, 0f, 0f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                frame.set(textureName, mTextureMatrix, mSurfaceTextureMatrix,
                        geometryOf(output), output.mSize.getWidth(), output.mSize.getHeight(),
                        timestampNanos,
                        GlMath.viewport(output.mScaleType, output.mFrameSize, output.mSize));
                if (renderer == null || !renderer.onDrawFrame(frame)) {
                    frame.drawCameraFrame();
                }
            }
            egl.setPresentationTime(output.mEglSurface, presentationNanos);
            egl.swapBuffers(output.mEglSurface);
        } catch (RuntimeException | LinkageError error) {
            // This output is gone, which happens when a use case is unbound a frame before the
            // renderer hears about it. The others keep drawing.
            Log.w(TAG, "Giving up on a frame output", error);
            output.mFailed = true;
            releaseOutput(output);
        }
    }

    /** Draws the camera's frame alone into a copy's output, as {@link #addCopy} describes. */
    private void drawPlain(@NonNull EglCore egl, @NonNull Output output, @NonNull GlFrame frame,
            int textureName, long timestampNanos, long presentationNanos) {
        if (output.mInputKey == null && mHlgFrameTexture != 0) {
            return;
        }
        egl.makeCurrent(output.mEglSurface);
        output.mTransform.onTextureTransform(mSurfaceTextureMatrix, mTextureMatrix);
        GLES20.glViewport(0, 0, output.mSize.getWidth(), output.mSize.getHeight());
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        frame.set(textureName, mTextureMatrix, mSurfaceTextureMatrix, null,
                output.mSize.getWidth(), output.mSize.getHeight(), timestampNanos,
                GlMath.viewport(output.mScaleType, output.mFrameSize, output.mSize));
        frame.drawCameraFrame();
        egl.setPresentationTime(output.mEglSurface, presentationNanos);
        egl.swapBuffers(output.mEglSurface);
    }

    /**
     * Has the renderer draw the picture the right way up as it is shown, and turns that onto the
     * output, for an output that holds the picture some other way round.
     *
     * <p>Not used without a renderer: the camera frame alone is drawn straight into the output
     * with the output's own matrix, which is the same picture for one pass instead of two.</p>
     *
     * @return false, having drawn nothing, when the output is already the right way up and the
     *     shape it is shown, so the renderer draws into it directly
     */
    private boolean drawThroughCanvas(@NonNull Output output, @NonNull FrameRenderer renderer,
            @NonNull GlFrame frame, int textureName, @Nullable Size inputSize,
            long timestampNanos) {
        Texture2dProgram canvasProgram = mCanvasProgram;
        if (inputSize == null || canvasProgram == null || output.mCanvasFailed) {
            return false;
        }
        Shown shown = output.mShown != null ? output.mShown : mShown;
        float[] asShown;
        float[] cameraAsShown;
        Size shownSize;
        try {
            float[] toBuffer = GlMath.outputToBuffer(mTextureMatrix, mSurfaceTextureMatrix);
            asShown = GlMath.outputAsShown(toBuffer, shown.mRotation, shown.mMirrored);
            shownSize = GlMath.shownSize(toBuffer, inputSize, output.mSize, shown.mRotation);
            cameraAsShown = GlMath.multiply(mTextureMatrix, GlMath.invertAffine(asShown));
        } catch (IllegalArgumentException error) {
            // A matrix that flattens the frame says nothing about how it is turned.
            Log.w(TAG, "Drawing straight into an output whose turn cannot be read", error);
            output.mCanvasFailed = true;
            return false;
        }
        if (GlMath.isIdentity(asShown) && shownSize.equals(output.mSize)) {
            return false;
        }
        ShownCanvas canvas = output.mCanvas;
        if (canvas == null) {
            canvas = new ShownCanvas();
            output.mCanvas = canvas;
        }
        try {
            canvas.bind(shownSize);
        } catch (IllegalStateException error) {
            Log.w(TAG, "Drawing straight into an output that is held turned", error);
            output.mCanvasFailed = true;
            canvas.release();
            output.mCanvas = null;
            return false;
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        int width = shownSize.getWidth();
        int height = shownSize.getHeight();
        frame.set(textureName, cameraAsShown, mSurfaceTextureMatrix, geometryOf(output), width,
                height, timestampNanos, new int[] {0, 0, width, height});
        if (!renderer.onDrawFrame(frame)) {
            frame.drawCameraFrame();
        }
        canvas.unbind();
        // Whatever the renderer left switched on would otherwise clip or blend the turn.
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        canvasProgram.draw(canvas.getTexture(), asShown,
                new int[] {0, 0, output.mSize.getWidth(), output.mSize.getHeight()});
        return true;
    }

    /** Asks the geometry source about the frame just consumed, keeping a renderer safe from it. */
    private void fillGeometry(@NonNull FrameGeometry geometry, @Nullable Size bufferSize) {
        geometry.clear();
        GeometrySource source = mGeometrySource;
        if (source == null) {
            return;
        }
        try {
            source.onFrameGeometry(geometry, bufferSize);
        } catch (RuntimeException error) {
            // A frame without geometry is still a frame worth drawing.
            Log.w(TAG, "Could not work out a frame's geometry", error);
            geometry.clear();
        }
    }

    /**
     * The camera's optics and position for a frame an output draws: those of the camera's own
     * input, or none for a second input, which they do not describe.
     */
    @Nullable
    private FrameGeometry geometryOf(@NonNull Output output) {
        return output.mInputKey == null ? mGeometry : null;
    }

    /**
     * Draws an HLG frame for an SDR output: the renderer draws in HLG into a 10-bit canvas the
     * right way up as shown, and the canvas is turned onto the output and tone-mapped.
     *
     * <p>A renderer that is not an {@link HdrFrameRenderer} is not handed the frame, which it
     * would read as SDR; the camera frame is shown alone until the backend has the camera stream
     * SDR again, which it does whenever such a renderer is set.</p>
     */
    private void drawHlg(@NonNull Output output, @Nullable FrameRenderer renderer,
            @NonNull GlFrame frame, long timestampNanos) {
        Texture2dProgram toneMap = mToneMapProgram;
        if (toneMap == null) {
            return;
        }
        Turn turn = turnOf(output);
        ShownCanvas canvas = output.mHdrCanvas;
        if (canvas == null) {
            canvas = new ShownCanvas(true /* tenBit */);
            output.mHdrCanvas = canvas;
        }
        canvas.bind(turn.mShownSize);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        int width = turn.mShownSize.getWidth();
        int height = turn.mShownSize.getHeight();
        // Upright, the frame is placed as the SDR path places it straight into the output, by
        // the output's scale type; turned, it fills the canvas, as the SDR canvas does.
        frame.setHlg(mHlgFrameTexture, turn.mUpright ? mTextureMatrix : turn.mCameraAsShown,
                mSurfaceTextureMatrix, mGeometry, width, height, timestampNanos, turn.mUpright
                        ? GlMath.viewport(output.mScaleType, output.mFrameSize, output.mSize)
                        : new int[] {0, 0, width, height});
        if (!(renderer instanceof HdrFrameRenderer) || !renderer.onDrawFrame(frame)) {
            frame.drawCameraFrame();
        }
        canvas.unbind();
        // Whatever the renderer left switched on would otherwise clip or blend the turn.
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        if (output.mHlg) {
            showOnHlgWindow(output, canvas.getTexture(), turn.mAsShown,
                    mLogEncoding && output.mEncoder ? mLogProgram : mCanvasProgram);
            return;
        }
        Texture2dProgram sdr = sdrProgram();
        if (sdr == null) {
            return;
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        sdr.draw(canvas.getTexture(), turn.mAsShown,
                new int[] {0, 0, output.mSize.getWidth(), output.mSize.getHeight()});
    }

    /**
     * Draws an SDR frame for an HLG encoder: the renderer draws it as it draws any SDR frame, the
     * right way up as shown, into an 8-bit canvas, and the canvas is turned onto the encoder and
     * moved into HLG ({@link #SDR_TO_HLG_SHADER}), or into log for a log recording. This is how a
     * recording carried on to a camera that streams no HLG goes on.
     *
     * @return whether anything was drawn
     */
    private boolean drawSdrOnHlg(@NonNull Output output, @Nullable FrameRenderer renderer,
            @NonNull GlFrame frame, int textureName, long timestampNanos) {
        Texture2dProgram toHlg = mLogEncoding ? mSdrToLogProgram : mSdrToHlgProgram;
        if (toHlg == null) {
            return false;
        }
        Turn turn = turnOf(output);
        ShownCanvas canvas = output.mCanvas;
        if (canvas == null) {
            canvas = new ShownCanvas();
            output.mCanvas = canvas;
        }
        canvas.bind(turn.mShownSize);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        int width = turn.mShownSize.getWidth();
        int height = turn.mShownSize.getHeight();
        frame.set(textureName, turn.mUpright ? mTextureMatrix : turn.mCameraAsShown,
                mSurfaceTextureMatrix, geometryOf(output), width, height, timestampNanos,
                turn.mUpright
                        ? GlMath.viewport(output.mScaleType, output.mFrameSize, output.mSize)
                        : new int[] {0, 0, width, height});
        if (renderer == null || !renderer.onDrawFrame(frame)) {
            frame.drawCameraFrame();
        }
        canvas.unbind();
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        showOnHlgWindow(output, canvas.getTexture(), turn.mAsShown, toHlg);
        return true;
    }

    /** How an output's frame is turned from the way it is held to the way it is shown. */
    private static final class Turn {
        /** Turns the canvas, drawn as shown, onto the output. */
        @NonNull final float[] mAsShown;
        /** Samples the camera's texture as shown, for drawing into the canvas. */
        @NonNull final float[] mCameraAsShown;
        /** The size of the frame as shown, which the canvas takes. */
        @NonNull final Size mShownSize;
        /** Whether the output is held as it is shown, so the canvas needs no turn. */
        final boolean mUpright;

        Turn(@NonNull float[] asShown, @NonNull float[] cameraAsShown, @NonNull Size shownSize,
                boolean upright) {
            mAsShown = asShown;
            mCameraAsShown = cameraAsShown;
            mShownSize = shownSize;
            mUpright = upright;
        }
    }

    /**
     * How the frame just consumed is turned for an output, from {@link #mTextureMatrix} as the
     * output's transform left it.
     */
    @NonNull
    private Turn turnOf(@NonNull Output output) {
        Shown shown = output.mShown != null ? output.mShown : mShown;
        Size inputSize = mInputSize;
        float[] asShown = GlMath.identity();
        float[] cameraAsShown = mTextureMatrix;
        Size shownSize = output.mSize;
        if (inputSize != null) {
            try {
                float[] toBuffer = GlMath.outputToBuffer(mTextureMatrix, mSurfaceTextureMatrix);
                asShown = GlMath.outputAsShown(toBuffer, shown.mRotation, shown.mMirrored);
                shownSize = GlMath.shownSize(toBuffer, inputSize, output.mSize, shown.mRotation);
                cameraAsShown = GlMath.multiply(mTextureMatrix, GlMath.invertAffine(asShown));
            } catch (IllegalArgumentException error) {
                // A matrix that flattens the frame says nothing about how it is turned, so it is
                // drawn as it is held, as the SDR path draws it.
                asShown = GlMath.identity();
                cameraAsShown = mTextureMatrix;
                shownSize = output.mSize;
            }
        }
        boolean upright = GlMath.isIdentity(asShown) && shownSize.equals(output.mSize);
        return new Turn(asShown, cameraAsShown, shownSize, upright);
    }

    /**
     * The EGL surface for an output: an HLG window for one that asked to be, unless EGL refuses
     * it, in which case the output is tone-mapped like any other.
     */
    @NonNull
    private static EGLSurface createSurface(@NonNull EglCore egl, @NonNull Output output) {
        if (output.mHlg) {
            try {
                return egl.createHlgWindowSurface(output.mSurface);
            } catch (IllegalStateException error) {
                Log.w(TAG, "No HLG window here, so this output is tone-mapped", error);
                output.mHlg = false;
            }
        }
        return egl.createWindowSurface(output.mSurface);
    }

    /**
     * Shows a 10-bit HLG canvas, drawn in the main context, on an HLG window, which only the HLG
     * context draws into. The canvas is waited for there, because a context sees another's
     * drawing only once it has finished.
     */
    private void showOnHlgWindow(@NonNull Output output, int canvasTexture,
            @NonNull float[] asShown, @Nullable Texture2dProgram program) {
        EglCore egl = mEgl;
        EGLSurface surface = output.mEglSurface;
        if (egl == null || program == null || surface == null) {
            return;
        }
        long fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        GLES20.glFlush();
        egl.makeCurrentHlg(surface);
        if (fence != 0) {
            GLES30.glWaitSync(fence, 0, GLES30.GL_TIMEOUT_IGNORED);
            GLES30.glDeleteSync(fence);
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        program.draw(canvasTexture, asShown,
                new int[] {0, 0, output.mSize.getWidth(), output.mSize.getHeight()});
    }

    /**
     * When an output is told a frame happened, which for an encoder is on its own clock, or
     * {@link TimeLapse#SKIP} for a frame the output's time-lapse leaves out.
     */
    private static long presentationTime(@NonNull Output output, long timestampNanos) {
        if (!output.mEncoder && output.mTimeLapse == null) {
            return timestampNanos;
        }
        long monotonicNanos = System.nanoTime();
        long realtimeNanos = SystemClock.elapsedRealtimeNanos();
        if (output.mRealtimeClock == null) {
            output.mRealtimeClock =
                    GlMath.isOnRealtimeClock(timestampNanos, monotonicNanos, realtimeNanos);
        }
        long stamp = output.mEncoder && output.mRealtimeClock
                ? timestampNanos - (realtimeNanos - monotonicNanos)
                : timestampNanos;
        if (output.mTimeLapse == null) {
            return stamp;
        }
        return output.mTimeLapse.presentationTime(stamp, !output.mEncoder && output.mRealtimeClock,
                monotonicNanos, realtimeNanos);
    }

    private void releaseOutput(@Nullable Output output) {
        EglCore egl = mEgl;
        if (output == null) {
            return;
        }
        if (output.mCanvas != null) {
            output.mCanvas.release();
            output.mCanvas = null;
        }
        if (output.mHdrCanvas != null) {
            output.mHdrCanvas.release();
            output.mHdrCanvas = null;
        }
        if (output.mEglSurface == null) {
            return;
        }
        if (egl != null) {
            egl.releaseSurface(output.mEglSurface);
        }
        output.mEglSurface = null;
    }

    /**
     * Runs on the render thread, and has to cope with being called part way through
     * {@link #initialize} - which is the whole reason every field it touches is nullable.
     */
    private void releaseGl() {
        mRunning = false;
        // Drawn while the renderer is still up, rather than lost or drawn without it.
        drawMaskedStillNow();
        if (mEgl != null) {
            try {
                // Keep the offscreen surface current for teardown so destroying window surfaces
                // below does not leave GL calls (including ExternalCameraTexture cleanup) with no
                // current context.
                mEgl.makeCurrent();
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not make EGL current while releasing the renderer", error);
            }
        }
        FrameRenderer renderer = mRenderer;
        if (renderer != null && mProgram != null) {
            try {
                renderer.onRendererStopped();
            } catch (RuntimeException error) {
                Log.w(TAG, "A frame renderer threw on the way out", error);
            }
        }
        for (Output output : mOutputs.values()) {
            releaseOutput(output);
        }
        mOutputs.clear();
        for (Map.Entry<FrameCopy, Copy> copy : mCopies.entrySet()) {
            releaseOutput(copy.getValue().mOutput);
            copy.getKey().onCopyEnded();
        }
        mCopies.clear();
        for (Input input : mInputs.values()) {
            releaseInput(input);
        }
        mInputs.clear();
        releaseStillInput();
        mPendingFrameStill = null;
        if (mSurfaceTexture != null) {
            mSurfaceTexture.setOnFrameAvailableListener(null);
            mSurfaceTexture.release();
            mSurfaceTexture = null;
        }
        if (mTextureName != 0) {
            CameraTextureProvider provider = mTextureProvider;
            ExternalCameraTexture external = mExternalTexture;
            if (external != null) {
                external.onReleaseCameraTexture(mTextureName);
            } else if (provider != null) {
                provider.onReleaseCameraTexture(mTextureName);
            } else if (mProgram != null) {
                mProgram.deleteTexture(mTextureName);
            }
            mTextureName = 0;
        }
        if (mCanvasProgram != null) {
            mCanvasProgram.release();
            mCanvasProgram = null;
        }
        releaseHdrInput();
        if (mProgram != null) {
            mProgram.release();
            mProgram = null;
        }
        mFrame = null;
        if (mEgl != null) {
            mEgl.release();
            mEgl = null;
        }
    }

    /** Gives back what draws an HLG stream. */
    private void releaseHdrInput() {
        mHdrInputReady = false;
        mHlgOutputReady = false;
        mHlgFrameTexture = 0;
        if (mHdrInput != null && Build.VERSION.SDK_INT >= 34) {
            mHdrInput.release();
        }
        mHdrInput = null;
        if (mToneMapProgram != null) {
            mToneMapProgram.release();
            mToneMapProgram = null;
        }
        if (mLogProgram != null) {
            mLogProgram.release();
            mLogProgram = null;
        }
        if (mSdrToHlgProgram != null) {
            mSdrToHlgProgram.release();
            mSdrToHlgProgram = null;
        }
        if (mSdrToLogProgram != null) {
            mSdrToLogProgram.release();
            mSdrToLogProgram = null;
        }
        if (mLogPreviewProgram != null) {
            mLogPreviewProgram.release();
            mLogPreviewProgram = null;
        }
        if (mLogLookShader != null) {
            mLogLookShader.stop();
            mLogLookShader = null;
        }
        if (mHlgFrameProgram != null) {
            mHlgFrameProgram.release();
            mHlgFrameProgram = null;
        }
        if (mFrame != null) {
            mFrame.setProgram2d(null);
        }
    }
}
