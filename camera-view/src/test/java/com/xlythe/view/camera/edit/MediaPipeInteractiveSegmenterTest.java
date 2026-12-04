package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;

import com.google.mediapipe.framework.image.BitmapExtractor;
import com.google.mediapipe.framework.image.ByteBufferImageBuilder;
import com.google.mediapipe.framework.image.MPImage;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * MediaPipe's mask becomes the selector's grid, from floats or from bytes, and the segmenter is
 * given each picture once however many points it is asked about. The segmenter loads a native
 * library as its class loads, so a stand-in for the calls into it answers with masks built by
 * hand.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MediaPipeInteractiveSegmenterTest {
    private static final float TOLERANCE = 1e-6f;

    @Test
    public void aFloatMaskIsTheGridAsItIs() throws IOException {
        float[] confidence = {0f, 0.25f, 0.5f, 1f, 0.75f, 0f};

        ObjectSelector.Grid grid = MediaPipeInteractiveSegmenter.toGrid(floats(confidence, 3, 2));

        assertEquals(3, grid.width);
        assertEquals(2, grid.height);
        assertArrayEquals(confidence, grid.confidence, TOLERANCE);
    }

    @Test
    public void aByteMaskIsReadAsFractionsOf255() throws IOException {
        ByteBuffer buffer = ByteBuffer.allocateDirect(4);
        buffer.put(new byte[] {0, (byte) 255, (byte) 51, 0}).position(0);
        MPImage mask = new ByteBufferImageBuilder(buffer, 2, 2, MPImage.IMAGE_FORMAT_ALPHA)
                .build();

        ObjectSelector.Grid grid = MediaPipeInteractiveSegmenter.toGrid(mask);

        assertArrayEquals(new float[] {0f, 1f, 0.2f, 0f}, grid.confidence, TOLERANCE);
    }

    @Test
    public void aMaskOfAnyOtherSizeIsAFailure() {
        ByteBuffer buffer = ByteBuffer.allocateDirect(8);
        MPImage mask = new ByteBufferImageBuilder(buffer, 1, 1, MPImage.IMAGE_FORMAT_RGBA)
                .build();

        assertThrows(IOException.class, () -> MediaPipeInteractiveSegmenter.toGrid(mask));
    }

    @Test
    public void eachPictureIsReadOnceAndEachPointAskedAbout() throws IOException {
        Bitmap first = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888);
        Bitmap second = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888);
        RecordingCall call = new RecordingCall();
        MediaPipeInteractiveSegmenter segmenter = new MediaPipeInteractiveSegmenter(call);

        segmenter.segmentAt(first, 0.25f, 0.75f);
        segmenter.segmentAt(first, 0.5f, 0.5f);
        segmenter.segmentAt(second, 0.1f, 0.2f);
        segmenter.close();

        assertEquals("a picture once, until another", 2, call.images.size());
        assertSame(first, BitmapExtractor.extract(call.images.get(0)));
        assertSame(second, BitmapExtractor.extract(call.images.get(1)));
        assertEquals(3, call.points.size());
        assertArrayEquals(new float[] {0.25f, 0.75f}, call.points.get(0), TOLERANCE);
        assertFalse("left for the selector to recycle", first.isRecycled());
        assertEquals(1, call.closes);
    }

    private static MPImage floats(float[] confidence, int width, int height) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(confidence.length * 4)
                .order(ByteOrder.nativeOrder());
        buffer.asFloatBuffer().put(confidence);
        return new ByteBufferImageBuilder(buffer, width, height, MPImage.IMAGE_FORMAT_VEC32F1)
                .build();
    }

    /** Records what the segmenter is given, and answers with a one-cell mask. */
    private static final class RecordingCall implements MediaPipeInteractiveSegmenter.Call {
        final List<MPImage> images = new ArrayList<>();
        final List<float[]> points = new ArrayList<>();
        int closes;

        @Override
        public void setImage(@NonNull MPImage image) {
            images.add(image);
        }

        @NonNull
        @Override
        public MPImage segment(float x, float y) {
            points.add(new float[] {x, y});
            return floats(new float[] {1f}, 1, 1);
        }

        @Override
        public void close() {
            closes++;
        }
    }
}
