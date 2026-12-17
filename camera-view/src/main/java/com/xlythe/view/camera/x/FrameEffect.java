package com.xlythe.view.camera.x;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.SurfaceTexture;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import androidx.camera.core.CameraEffect;
import androidx.camera.core.ProcessingException;
import androidx.camera.core.SurfaceOutput;
import androidx.camera.core.SurfaceProcessor;
import androidx.camera.core.SurfaceRequest;
import androidx.core.util.Consumer;

import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlMath;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.TimeLapse;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * The GL core, offered to CameraX as the thing that sits between the camera and the outputs.
 *
 * <p>CameraX asks for one surface to write frames into and hands back one per output it wants
 * drawn, each with its own size and its own transform. That is exactly the shape of
 * {@link FrameRenderThread}, so there is very little here: the camera's
 * {@link SurfaceTexture} wrapped in the surface CameraX asked for, and each output registered with
 * the renderer.</p>
 *
 * <p>The rotation, the mirror and the crop all come from {@link SurfaceOutput#updateTransformMatrix},
 * never from anything worked out here. CameraX already knows the sensor orientation, the target
 * rotation, the view port and the mirror mode each use case was configured with - including the
 * front-camera mirroring this library's own settings drive - and it publishes the answer per
 * output. Recomputing any of it would be a second opinion that disagrees on some device. The one
 * correction is where a recording's crop sits: see {@link Processor#onOutputSurface}.</p>
 */
final class FrameEffect extends CameraEffect {
    /** Log tag shared with the camera modules. */
    private static final String TAG = ICameraModule.TAG;
    /** Whether to log what the effect is doing. */
    private static final boolean DEBUG = ICameraModule.DEBUG;

    /**
     * The outputs CameraX draws through the effect: the preview and the recording.
     *
     * <p>The still is left out. CameraX would share one camera stream between all three, which
     * makes every photograph the preview's resolution, so a still is taken from the camera at its
     * own and drawn through the renderer afterwards, by {@link #drawStill}. Anything a caller
     * draws therefore lands in both files as well as on the screen, which is the point of putting
     * the frames through GL in the first place.</p>
     */
    static final int TARGETS = PREVIEW | VIDEO_CAPTURE;

    /** What CameraX hands its surfaces to. */
    private final Processor mProcessor;
    /** Who created the camera texture, or null for the render thread's own. */
    @Nullable private final CameraTextureProvider mTextureProvider;

    /**
     * What draws the recording on this effect's thread, from the recording's own stream, while
     * one is bound that way. See {@link #startRecordingStream}.
     */
    @Nullable private Processor mRecordingProcessor;

    /**
     * Brings up the renderer and wraps it in an effect, or returns null if this device will not
     * give us a GL context - which the caller answers by binding without an effect.
     */
    @Nullable
    @MainThread
    static FrameEffect create(
            int targets,
            @NonNull Executor executor,
            @Nullable FrameRenderer renderer,
            @Nullable CameraTextureProvider textureProvider,
            @Nullable FrameRenderThread.GeometrySource geometrySource,
            @NonNull Consumer<Throwable> errorListener) {
        return create(targets, executor, renderer, textureProvider, geometrySource,
                false /* hdrInputAllowed */, errorListener);
    }

    /**
     * {@link #create}, with the context made able to draw an HLG camera stream where it can: for
     * one of the library's own renderers, on Android 14 and up, asked for only while HDR is.
     */
    @Nullable
    @MainThread
    static FrameEffect create(
            int targets,
            @NonNull Executor executor,
            @Nullable FrameRenderer renderer,
            @Nullable CameraTextureProvider textureProvider,
            @Nullable FrameRenderThread.GeometrySource geometrySource,
            boolean hdrInputAllowed,
            @NonNull Consumer<Throwable> errorListener) {
        FrameRenderThread renderThread = new FrameRenderThread("CameraViewFrameRenderer");
        renderThread.setCameraTextureProvider(textureProvider);
        renderThread.setFrameRenderer(renderer);
        renderThread.setHdrInputAllowed(hdrInputAllowed);
        renderThread.setGeometrySource(geometrySource);
        if (!renderThread.start()) {
            return null;
        }
        return new FrameEffect(targets, new Processor(renderThread, executor, false, null),
                textureProvider, executor, errorListener);
    }

    private FrameEffect(
            int targets,
            @NonNull Processor processor,
            @Nullable CameraTextureProvider textureProvider,
            @NonNull Executor executor,
            @NonNull Consumer<Throwable> errorListener) {
        // The only constructor CameraX leaves unrestricted: every overload naming an output
        // option or a transformation is RestrictTo(LIBRARY_GROUP), as are the constants. Both of
        // its defaults turn out to be the ones to want.
        //
        // One output shared by the preview and the recording, rather than one each. A still
        // target is not offered one either way: given its own output, the still aborts the
        // process in the platform's media code the moment the effect binds on a Pixel 7 Pro,
        // "RGBA override BLOB format buffer should have height == width", that output being
        // allocated as a BLOB the driver accepts only square. Hence drawStill.
        //
        // TRANSFORMATION_ARBITRARY rather than CAMERA_AND_SURFACE_ROTATION. The latter describes
        // the processor more exactly - it draws with the matrix CameraX hands each output, so
        // both rotations are already applied - but it changes nothing a caller can see here, and
        // it is measured rather than assumed: a capture drawn through the effect is the same
        // shape as one taken without it, once each file's own orientation is applied. The two
        // paths record that orientation differently, one in the pixels and one in the Exif tag,
        // which is the distinction FrameEffectDeviceTest holds.
        super(targets, executor, processor, errorListener);
        mProcessor = processor;
        mTextureProvider = textureProvider;
    }

    /**
     * Swaps what draws each frame, without a rebind.
     *
     * <p>The context, the thread and the texture all stay as they are, which is why this is worth
     * having: tearing the renderer down to change what it draws would drop frames and, with a
     * texture somebody else created, would not be possible at all.</p>
     */
    void setFrameRenderer(@Nullable FrameRenderer renderer) {
        mProcessor.mRenderThread.setFrameRenderer(renderer);
    }

    /** The thread that draws every output of this effect, which an encoder of ours can join. */
    @NonNull
    FrameRenderThread getRenderThread() {
        return mProcessor.mRenderThread;
    }

    /**
     * The size of the frames the camera writes into this effect's own stream, the one it is bound
     * on, or null before CameraX has asked for it. Read on the render thread, as the frames come.
     */
    @AnyThread
    @Nullable
    Size getInputSize() {
        return mProcessor.mInputSize;
    }

    /**
     * Whether the frames CameraX last gave this effect came straight from the camera, carrying
     * its transform, or null before CameraX has said. They don't where CameraX shares one stream
     * between the preview and the recording: its sharing node has already drawn them.
     */
    @MainThread
    @Nullable
    Boolean isInputFromCamera() {
        return mProcessor.mInputFromCamera;
    }

    /**
     * Whether the camera is still rendering into this provider's texture.
     *
     * <p>The texture is created once, when the renderer starts, so a different provider is a
     * different effect rather than a setting on this one.</p>
     */
    boolean usesTextureFrom(@Nullable CameraTextureProvider provider) {
        return mTextureProvider == provider;
    }

    /** Whether the context was made to draw an HLG stream, which is fixed once it is made. */
    @MainThread
    boolean isHdrInputAllowed() {
        return mProcessor.mRenderThread.isHdrInputAllowed();
    }

    /**
     * Whether this effect draws an HLG camera stream into an HLG output: its context came up with
     * OpenGL ES 3.0, a GPU that samples raw Y'CbCr, and EGL's 10-bit HLG windows.
     */
    @MainThread
    boolean drawsHlg() {
        FrameRenderThread renderThread = mProcessor.mRenderThread;
        return renderThread.isHdrInputReady() && renderThread.canDrawHlgOutput();
    }

    /**
     * Whether the output CameraX asks for next is HLG: the camera streams HLG into the effect for
     * an HLG preview or recording, and the one output shared by both is drawn in HLG to match. Set
     * before each bind, since the output is asked for as the use cases bind.
     */
    @MainThread
    void setHlgOutput(boolean hlg) {
        mProcessor.mHlgOutput = hlg;
    }

    /**
     * How the camera's frames are shown, so that a renderer draws them the right way up.
     *
     * <p>Needed because the effect has one output for the preview and the recording, and CameraX
     * turns it for each of them after it is drawn. That output is held in whatever
     * orientation CameraX chose, and only how the frames end up shown says how to turn a
     * renderer's drawing onto it.</p>
     *
     * @param rotationDegrees how far the camera's buffer is turned clockwise to be shown
     * @param mirrored whether it is then shown mirrored left to right, as a front camera's is
     */
    void setShownOrientation(@GlMath.Rotation int rotationDegrees, boolean mirrored) {
        mProcessor.mRenderThread.setShownOrientation(rotationDegrees, mirrored);
    }

    /**
     * This pipeline offered for the preview alone, for a bind whose recording is drawn from a
     * stream of its own by {@link #startRecordingStream}.
     *
     * <p>The same processor, so the same thread, texture and renderer: only what CameraX routes
     * through it changes. The still is left out, because CameraX accepts the preview and the
     * recording apart only as one effect each, and a still with an effect of its own is the
     * output that aborts the process on a Pixel 7 Pro.</p>
     */
    @NonNull
    @MainThread
    CameraEffect forPreview() {
        return new TargetedEffect(PREVIEW, getExecutor(), mProcessor, getErrorListener());
    }

    /**
     * An effect for the recording alone, drawn from a stream of its own on this effect's thread
     * and through its renderer: every frame, or the ones a time-lapse keeps.
     *
     * <p>A separate effect because CameraX shares one output between every use case an effect
     * covers, and its own processor then copies that output into each of them. That processor
     * writes the encoder and closes the encoder's surface on its own GL thread, which can stick
     * for good, and the encoder and the microphone are then never let go (#521). The output here
     * is ours, closed from the main thread. A time-lapse kept on a shared output would also keep
     * one frame in many on the preview. It still comes to this thread, because the renderer is
     * the caller's and runs on one thread only.</p>
     *
     * <p>Replaces any recording stream already started here.</p>
     *
     * @param timeLapse which frames the recording keeps and when they play, or null for every
     *     frame as it was taken
     */
    @NonNull
    @MainThread
    CameraEffect startRecordingStream(@Nullable TimeLapse timeLapse) {
        stopRecordingStream();
        Processor processor =
                new Processor(mProcessor.mRenderThread, getExecutor(), true, timeLapse);
        mRecordingProcessor = processor;
        return new TargetedEffect(VIDEO_CAPTURE, getExecutor(), processor, getErrorListener());
    }

    /**
     * Copies the frames this effect gets into {@code copy}, as
     * {@link FrameRenderThread#addCopy} describes: those of the recording's own stream, started
     * by {@link #startRecordingStream}, or else those of the stream the effect is bound on.
     */
    @MainThread
    void addCopy(@NonNull FrameRenderThread.FrameCopy copy, boolean fromRecordingStream) {
        mProcessor.mRenderThread.addCopy(copy, fromRecordingStream ? mRecordingProcessor : null);
    }

    /** Stops what {@link #addCopy} started, as {@link FrameRenderThread#removeCopy} does. */
    @MainThread
    void removeCopy(@NonNull FrameRenderThread.FrameCopy copy) {
        mProcessor.mRenderThread.removeCopy(copy);
    }

    /** Closes what {@link #startRecordingStream} drew into and lets its stream go. */
    @MainThread
    void stopRecordingStream() {
        Processor processor = mRecordingProcessor;
        mRecordingProcessor = null;
        if (processor != null) {
            processor.release();
        }
    }

    /**
     * Draws a still the camera took through the renderer, at the still's own size, into the given
     * surface - as Camera2 draws one the camera writes into the renderer itself.
     *
     * <p>The frame goes into the renderer's still input as the camera's buffer, neither turned nor
     * mirrored, and is drawn with the matrix that shows it the right way up. So a renderer is
     * handed a still exactly as it is handed every preview frame, and draws on it what it draws
     * on them.</p>
     *
     * @param frame the camera's frame, cropped to what the preview showed
     * @param rotationDegrees how far the frame is turned clockwise to be shown
     * @param mirrored whether it is then shown mirrored left to right, as a front camera's is
     * @param into what to draw into, the size of the frame once turned
     * @param onDrawn called on the render thread once the still has been drawn
     * @param timestampNanos when the camera took the frame, on the clock its preview frames
     *     carry, so the renderer draws it with what it made nearest to that moment
     * @return whether the still went in, which it cannot once the renderer has stopped
     */
    @WorkerThread
    boolean drawStill(@NonNull Bitmap frame, @GlMath.Rotation int rotationDegrees,
            boolean mirrored, @NonNull Surface into, @NonNull Runnable onDrawn,
            long timestampNanos) {
        FrameRenderThread renderThread = mProcessor.mRenderThread;
        Size size = new Size(frame.getWidth(), frame.getHeight());
        Surface input = renderThread.createStillInput(size);
        if (input == null) {
            return false;
        }
        boolean armed = renderThread.drawStillInto(into, shownSize(size, rotationDegrees),
                GlMath.ScaleType.FILL_CENTER,
                (surfaceTextureMatrix, matrix) -> System.arraycopy(
                        GlMath.uprightMatrix(surfaceTextureMatrix, rotationDegrees, mirrored), 0,
                        matrix, 0, matrix.length),
                onDrawn, timestampNanos);
        if (!armed) {
            return false;
        }
        Canvas canvas;
        try {
            canvas = input.lockCanvas(null);
        } catch (IllegalArgumentException | IllegalStateException
                | Surface.OutOfResourcesException error) {
            Log.w(TAG, "The renderer's still input would not take the frame", error);
            renderThread.cancelStill();
            return false;
        }
        try {
            canvas.drawBitmap(frame, 0f, 0f, null);
        } finally {
            input.unlockCanvasAndPost(canvas);
        }
        return true;
    }

    /** The size of a frame of the given size once it is turned to be shown. */
    @NonNull
    static Size shownSize(@NonNull Size frame, @GlMath.Rotation int rotationDegrees) {
        return rotationDegrees % 180 == 0 ? frame : new Size(frame.getHeight(), frame.getWidth());
    }

    /**
     * Stops drawing while CameraX still has this effect bound, for one a new effect replaces at
     * the next bind, ahead of {@link #release} after the unbind. Nothing more is drawn into the
     * outputs, and the renderer stops now, before the new effect starts the same renderer on its
     * own thread.
     */
    @MainThread
    void stopDrawing() {
        mProcessor.stopDrawing();
        // Blocks until the renderer has stopped, and the outputs above have gone with it.
        mProcessor.mRenderThread.stopFrameRenderer();
    }

    /**
     * Stops drawing and closes every output at once, and gives the GL context and the camera's
     * texture back once CameraX has given back every surface it was handed over that texture.
     */
    @MainThread
    void release() {
        stopRecordingStream();
        mProcessor.release();
        // Blocks until the renderer has stopped, so a new effect can start the same renderer, and
        // until the outputs above, surfaces the next bind may hand a new effect, are let go.
        mProcessor.mRenderThread.stopFrameRenderer();
        // CameraX lets a session go on its own threads after an unbind, and one still being
        // configured fails on an abandoned surface, which errors the camera that binds next.
        mProcessor.whenInputsReturned(mProcessor.mRenderThread::stop);
    }

    /** Another set of targets for a processor this effect already has. */
    private static final class TargetedEffect extends CameraEffect {
        private TargetedEffect(int targets, @NonNull Executor executor,
                @NonNull SurfaceProcessor processor, @NonNull Consumer<Throwable> errorListener) {
            super(targets, executor, processor, errorListener);
        }
    }

    /**
     * Everything CameraX calls, on the executor the effect was built with - the main thread, which
     * is where this module does all of its work. The render thread is told about outputs through
     * its own thread-safe methods.
     */
    private static final class Processor implements SurfaceProcessor {
        /** The thread that draws every output. */
        private final FrameRenderThread mRenderThread;
        /** Where CameraX reports that a surface it was given or asked for is done with. */
        private final Executor mExecutor;

        /**
         * Whether the outputs are drawn from a stream of their own, an input of the render
         * thread's keyed by this processor, rather than from the camera's main input.
         */
        private final boolean mOwnStream;

        /** Which frames the outputs keep, for a time-lapse, or null to keep every frame. */
        @Nullable private final TimeLapse mTimeLapse;

        /** The outputs CameraX has given us and not yet asked for back. Main thread only. */
        private final Set<SurfaceOutput> mOutputs = new LinkedHashSet<>();

        /** Whether the effect has been released, after which new surfaces are refused. */
        private boolean mReleased;

        /**
         * The size of the camera's frames in the stream this processor was last given, set on the
         * main thread and read on the render thread; null before one is given.
         */
        @Nullable private volatile Size mInputSize;

        /** Whether outputs are drawn in HLG, as the bind they come from asked. Main thread only. */
        private boolean mHlgOutput;

        /**
         * Whether the input CameraX last gave carries the camera's transform, which it doesn't
         * when another node drew it first; null before CameraX has said. Main thread only.
         */
        @Nullable private Boolean mInputFromCamera;

        /** Input surfaces CameraX has been handed and not yet given back. Main thread only. */
        private int mInputsHeld;

        /**
         * What runs once CameraX has given every input surface back, or null. Main thread only.
         */
        @Nullable private Runnable mOnInputsReturned;

        private Processor(@NonNull FrameRenderThread renderThread, @NonNull Executor executor,
                boolean ownStream, @Nullable TimeLapse timeLapse) {
            mRenderThread = renderThread;
            mExecutor = executor;
            mOwnStream = ownStream;
            mTimeLapse = timeLapse;
        }

        @Override
        public void onInputSurface(@NonNull SurfaceRequest request) throws ProcessingException {
            SurfaceTexture texture = mReleased ? null : mOwnStream
                    ? mRenderThread.addInput(this, request.getResolution())
                    : mRenderThread.getInputSurfaceTexture();
            if (texture == null) {
                // Answered as well as reported: the request is a promise CameraX waits on, and
                // throwing alone would leave it waiting.
                request.willNotProvideSurface();
                throw new ProcessingException();
            }
            if (!mOwnStream) {
                mRenderThread.setInputBufferSize(request.getResolution());
            }
            mInputSize = request.getResolution();
            request.setTransformationInfoListener(mExecutor,
                    info -> mInputFromCamera = info.hasCameraTransform());
            // A new Surface per request over the one SurfaceTexture, which is how a rebind at a
            // different resolution is honoured. The previous one is released from the result
            // consumer rather than here, because that only runs once CameraX has stopped writing
            // to it.
            Surface surface = new Surface(texture);
            mInputsHeld++;
            request.provideSurface(surface, mExecutor, result -> {
                surface.release();
                if (DEBUG) {
                    Log.d(TAG, "Frame input surface released with result " + result.getResultCode());
                }
                mInputsHeld--;
                Runnable onReturned = mOnInputsReturned;
                if (mInputsHeld == 0 && onReturned != null) {
                    mOnInputsReturned = null;
                    onReturned.run();
                }
            });
        }

        /** Runs the given work once CameraX holds no input surface, which may be now. */
        @MainThread
        private void whenInputsReturned(@NonNull Runnable work) {
            if (mInputsHeld == 0) {
                work.run();
            } else {
                mOnInputsReturned = work;
            }
        }

        @Override
        public void onOutputSurface(@NonNull SurfaceOutput output) throws ProcessingException {
            if (mReleased) {
                output.close();
                throw new ProcessingException();
            }
            Surface surface = output.getSurface(mExecutor, event -> {
                // CameraX wants this output back, which happens when its use case is unbound.
                // Drawing has to stop before it is closed, or the next frame draws into a surface
                // that has been handed to somebody else.
                mRenderThread.removeOutput(output);
                mOutputs.remove(output);
                output.close();
            });
            mOutputs.add(output);
            Size size = output.getSize();
            // A recording carried on to the other camera is cut from the corner of that camera's
            // frame: CameraX keeps the recording's size there by putting its crop at the origin.
            // The view port it was cut to is centred, as every one this library binds is, so
            // the cut is moved back to the middle; elsewhere it is there already.
            boolean recording = output.getTargets() == VIDEO_CAPTURE;
            FrameRenderThread.TextureTransform transform = (surfaceTextureMatrix, into) -> {
                output.updateTransformMatrix(into, surfaceTextureMatrix);
                if (recording) {
                    GlMath.centerOnFrame(into, surfaceTextureMatrix);
                }
            };
            if (mOwnStream) {
                mRenderThread.addStreamOutput(output, this, surface, size, transform, mTimeLapse);
                return;
            }
            // The frame is the size of the output, because the matrix above has already rotated
            // and cropped the camera's buffer to fill it. So the scale type decides nothing here -
            // which is the intent: where the frame sits is CameraX's answer, not ours.
            mRenderThread.addOutput(output, surface, size, size, GlMath.ScaleType.FILL_CENTER,
                    transform, mHlgOutput ? HdrEglSurface.HLG : HdrEglSurface.NONE);
        }

        /** Stops drawing into every output, which stay open until {@link #release}. */
        @MainThread
        private void stopDrawing() {
            for (SurfaceOutput output : mOutputs) {
                mRenderThread.removeOutput(output);
            }
        }

        /** Closes every output, and lets a stream of its own go. The thread is the effect's. */
        @MainThread
        private void release() {
            if (mReleased) {
                return;
            }
            mReleased = true;
            for (SurfaceOutput output : mOutputs) {
                mRenderThread.removeOutput(output);
                output.close();
            }
            mOutputs.clear();
            if (mOwnStream) {
                mRenderThread.removeInput(this);
            }
        }
    }
}
