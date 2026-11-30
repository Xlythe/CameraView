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
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenterResult;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * MediaPipe's answer becomes the selector's grid: the object's confidence, row major, at the
 * mask's own size. The segmenter loads a native library as its class loads, so its results are
 * built by hand and handed back from a stand-in for the call into it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MediaPipeInteractiveSegmenterTest {
    private static final float TOLERANCE = 1e-6f;

    @Test
    public void theObjectsConfidenceIsTheGrid() throws IOException {
        float[] confidence = {0f, 0.25f, 0.5f, 1f, 0.75f, 0f};

        ObjectSelector.Grid grid = MediaPipeInteractiveSegmenter.toGrid(
                result(mask(confidence, 3, 2)));

        assertEquals(3, grid.width);
        assertEquals(2, grid.height);
        assertArrayEquals(confidence, grid.confidence, TOLERANCE);
    }

    @Test
    public void withTheBackgroundReportedTooTheObjectIsTheLastMask() throws IOException {
        float[] background = {1f, 1f};
        float[] object = {0f, 1f};

        ObjectSelector.Grid grid = MediaPipeInteractiveSegmenter.toGrid(
                result(mask(background, 2, 1), mask(object, 2, 1)));

        assertArrayEquals(object, grid.confidence, TOLERANCE);
    }

    @Test
    public void noMaskIsAFailure() {
        assertThrows(IOException.class, () -> MediaPipeInteractiveSegmenter.toGrid(
                ImageSegmenterResult.create(Optional.empty(), Optional.empty(),
                        Collections.emptyList(), 0L)));
        assertThrows(IOException.class, () -> MediaPipeInteractiveSegmenter.toGrid(result()));
    }

    @Test
    public void thePictureAndThePointReachTheModel() throws IOException {
        Bitmap picture = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888);
        List<MPImage> images = new ArrayList<>();
        List<float[]> points = new ArrayList<>();
        int[] closes = new int[1];
        MediaPipeInteractiveSegmenter segmenter = new MediaPipeInteractiveSegmenter(
                new MediaPipeInteractiveSegmenter.Call() {
                    @NonNull
                    @Override
                    public ImageSegmenterResult segment(@NonNull MPImage image, float x,
                            float y) {
                        images.add(image);
                        points.add(new float[] {x, y});
                        return result(mask(new float[] {1f}, 1, 1));
                    }

                    @Override
                    public void close() {
                        closes[0]++;
                    }
                });

        ObjectSelector.Grid grid = segmenter.segmentAt(picture, 0.25f, 0.75f);
        segmenter.close();

        assertSame(picture, BitmapExtractor.extract(images.get(0)));
        assertArrayEquals(new float[] {0.25f, 0.75f}, points.get(0), TOLERANCE);
        assertEquals(1, grid.width);
        assertFalse("left for the selector to recycle", picture.isRecycled());
        assertEquals(1, closes[0]);
    }

    private static MPImage mask(float[] confidence, int width, int height) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(confidence.length * 4)
                .order(ByteOrder.nativeOrder());
        buffer.asFloatBuffer().put(confidence);
        return new ByteBufferImageBuilder(buffer, width, height, MPImage.IMAGE_FORMAT_VEC32F1)
                .build();
    }

    private static ImageSegmenterResult result(MPImage... masks) {
        return ImageSegmenterResult.create(Optional.of(Arrays.asList(masks)), Optional.empty(),
                Collections.emptyList(), 0L);
    }
}
