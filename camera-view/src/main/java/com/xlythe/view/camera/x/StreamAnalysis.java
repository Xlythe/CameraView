package com.xlythe.view.camera.x;

import android.media.Image;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.annotation.WorkerThread;
import androidx.camera.core.ExperimentalGetImage;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.resolutionselector.ResolutionSelector;

import com.xlythe.view.camera.FrameStream;

import java.util.concurrent.Executor;

/**
 * Frame analysis's frames, read by CameraX's own analysis and handed to the stream.
 *
 * <p>A stream bound as a second Preview is filled through OpenGL whenever CameraX shares one
 * camera stream among more outputs than the camera holds, as it does beside a recording, and
 * OpenGL cannot write a buffer that is read as YUV. An analysis is a camera output of its own,
 * which CameraX never shares, and its frames are YUV already, so frames keep coming beside a
 * recording wherever the camera holds a preview, a recording and an analysis together.</p>
 */
final class StreamAnalysis {
    /** The stream the frames go to. */
    @NonNull final FrameStream.FrameSurfaceProvider stream;

    /** The use case that reads them. */
    @NonNull final ImageAnalysis useCase;

    StreamAnalysis(@NonNull FrameStream.FrameSurfaceProvider stream,
            @NonNull ImageAnalysis useCase) {
        this.stream = stream;
        this.useCase = useCase;
    }

    /**
     * An analysis that hands the stream frames labelled for the lens being bound.
     *
     * @param resolution the sizes the stream may have, as a second Preview for it would be given
     * @param orientation the bound lens's sensor rotation, which a stream's frames report
     * @param flipped whether the bound lens is shown mirrored
     * @param executor where frames are handed over, off CameraX's own threads
     */
    @MainThread
    @NonNull
    static StreamAnalysis create(@NonNull FrameStream.FrameSurfaceProvider stream,
            @NonNull ResolutionSelector resolution, int targetRotation, int orientation,
            boolean flipped, @NonNull Executor executor) {
        ImageAnalysis useCase = new ImageAnalysis.Builder()
                .setResolutionSelector(resolution)
                .setTargetRotation(targetRotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build();
        useCase.setAnalyzer(executor, new Feed(stream, orientation, flipped));
        return new StreamAnalysis(stream, useCase);
    }

    /**
     * Stops handing frames to the stream. The use case stays bound, with nothing to hand its
     * frames to, until it is unbound.
     */
    @MainThread
    void stop() {
        useCase.clearAnalyzer();
    }

    /**
     * Hands each frame CameraX analyzes to the stream, labelled for the lens it was bound for.
     *
     * <p>The labels are the bind's rather than the frame's own: a frame says how far to turn it
     * for the display's rotation, while a stream's frames report the sensor's, as the frames
     * written into a stream's surface do. A frame from a lens since switched away from keeps its
     * own lens's labels.</p>
     */
    static final class Feed implements ImageAnalysis.Analyzer {
        /** The stream the frames go to. */
        @NonNull private final FrameStream.FrameSurfaceProvider mStream;
        /** The bound lens's sensor rotation, in degrees. */
        private final int mOrientation;
        /** Whether the bound lens is shown mirrored. */
        private final boolean mFlipped;

        Feed(@NonNull FrameStream.FrameSurfaceProvider stream, int orientation,
                boolean flipped) {
            mStream = stream;
            mOrientation = orientation;
            mFlipped = flipped;
        }

        /**
         * Hands the frame over. CameraX sends the next only once this one is closed, which the
         * stream does when its analyzer returns, so a slow analyzer sees fewer frames rather
         * than older ones.
         */
        @OptIn(markerClass = ExperimentalGetImage.class)
        @WorkerThread
        @Override
        public void analyze(@NonNull ImageProxy frame) {
            Image image = frame.getImage();
            if (image == null) {
                frame.close();
                return;
            }
            mStream.offerFrame(image, mOrientation, mFlipped, frame::close);
        }
    }
}
