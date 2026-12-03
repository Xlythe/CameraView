package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.graphics.ImageFormat;
import android.media.FakeImage;
import android.media.Image;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.camera.core.ExperimentalGetImage;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.resolutionselector.ResolutionSelector;

import com.xlythe.view.camera.FrameStream;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** CameraX's analysis feeding a frame stream, in place of a second Preview for it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public final class StreamAnalysisTest {
    /**
     * Each frame goes to the stream labelled for the lens the analysis was bound for, which is
     * what a frame written into the stream's surface carries. Closing the frame is left to the
     * stream, which does it once its analyzer returns.
     */
    @OptIn(markerClass = ExperimentalGetImage.class)
    @Test
    public void framesGoToTheStreamLabelledForTheBoundLens() {
        RecordingFrames stream = new RecordingFrames();
        StreamAnalysis.Feed feed = new StreamAnalysis.Feed(stream, 270, true);
        FakeImage image = FakeImage.yuv(640, 480);
        ImageProxy frame = mock(ImageProxy.class);
        when(frame.getImage()).thenReturn(image);

        feed.analyze(frame);

        assertSame(image, stream.image);
        assertEquals("the sensor's rotation, as a stream's surface reports it",
                270, stream.orientation);
        assertTrue(stream.flipped);
        verify(frame, never()).close();
        stream.release.run();
        verify(frame, times(1)).close();
    }

    /** A frame with no image behind it has nothing to hand over, and goes straight back. */
    @OptIn(markerClass = ExperimentalGetImage.class)
    @Test
    public void aFrameWithoutAnImageGoesStraightBack() {
        RecordingFrames stream = new RecordingFrames();
        StreamAnalysis.Feed feed = new StreamAnalysis.Feed(stream, 90, false);
        ImageProxy frame = mock(ImageProxy.class);
        when(frame.getImage()).thenReturn(null);

        feed.analyze(frame);

        assertNull(stream.image);
        verify(frame, times(1)).close();
    }

    /**
     * The analysis reads YUV, which is what a frame stream reads, and keeps only the newest frame,
     * as the stream's own reader does.
     */
    @Test
    public void theAnalysisReadsTheNewestYuvFrame() {
        StreamAnalysis analysis = StreamAnalysis.create(new RecordingFrames(),
                new ResolutionSelector.Builder().build(), Surface.ROTATION_0, 90, false,
                Runnable::run);

        assertEquals(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888,
                analysis.useCase.getOutputImageFormat());
        assertEquals(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST,
                analysis.useCase.getBackpressureStrategy());
    }

    /** A frame stream as the analysis sees it, keeping the last frame handed over. */
    private static final class RecordingFrames implements FrameStream.FrameSurfaceProvider {
        /** The last image handed over, or null. */
        Image image;
        /** Its rotation. */
        int orientation;
        /** Whether its lens is mirrored. */
        boolean flipped;
        /** What gives it back. */
        Runnable release;

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            throw new AssertionError("a stream fed by analysis is never asked for its surface");
        }

        @Override
        public int getImageFormat() {
            return ImageFormat.YUV_420_888;
        }

        @Override
        public void offerFrame(@NonNull Image image, int orientation, boolean flipped,
                @NonNull Runnable release) {
            this.image = image;
            this.orientation = orientation;
            this.flipped = flipped;
            this.release = release;
        }
    }
}
