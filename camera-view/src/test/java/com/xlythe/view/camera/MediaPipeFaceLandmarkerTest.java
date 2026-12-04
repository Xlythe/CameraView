package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;

import com.google.mediapipe.framework.image.BitmapExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * MediaPipe's answer becomes the library's own: every face's landmarks, in order, as x, y and z.
 * The landmarker itself loads a native library as its class loads, so the results are mocked
 * and handed back from a stand-in for the call into it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MediaPipeFaceLandmarkerTest {
    private static final float TOLERANCE = 1e-6f;

    @Test
    public void everyFacesLandmarksAreKeptInOrder() {
        FaceLandmarkerResult result = result(
                Arrays.asList(NormalizedLandmark.create(0.1f, 0.2f, -0.3f),
                        NormalizedLandmark.create(0.4f, 0.5f, 0.6f)),
                Collections.singletonList(NormalizedLandmark.create(0.7f, 0.8f, 0.9f)));

        List<float[]> faces = MediaPipeFaceLandmarker.toFaces(result);

        assertEquals(2, faces.size());
        assertArrayEquals(new float[] {0.1f, 0.2f, -0.3f, 0.4f, 0.5f, 0.6f}, faces.get(0),
                TOLERANCE);
        assertArrayEquals(new float[] {0.7f, 0.8f, 0.9f}, faces.get(1), TOLERANCE);
    }

    @Test
    public void noFaceIsAnEmptyAnswer() {
        assertTrue(MediaPipeFaceLandmarker.toFaces(result()).isEmpty());
    }

    @Test
    public void thePictureAndItsTimeReachTheModel() {
        Bitmap picture = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888);
        RecordingDetector detector = new RecordingDetector(result(Collections.singletonList(
                NormalizedLandmark.create(0.25f, 0.75f, 0f))));
        MediaPipeFaceLandmarker landmarker = new MediaPipeFaceLandmarker(detector);

        List<float[]> faces = landmarker.detect(picture, 42L);

        assertSame("the picture itself, not a copy", picture,
                BitmapExtractor.extract(detector.images.get(0)));
        assertEquals(42L, detector.timestamps.get(0).longValue());
        assertArrayEquals(new float[] {0.25f, 0.75f, 0f}, faces.get(0), TOLERANCE);
        assertFalse("and left for the caller to recycle", picture.isRecycled());
    }

    @Test
    public void closingReleasesTheModel() {
        RecordingDetector detector = new RecordingDetector(result());

        new MediaPipeFaceLandmarker(detector).close();

        assertEquals(1, detector.closes);
    }

    @SafeVarargs
    private static FaceLandmarkerResult result(List<NormalizedLandmark>... faces) {
        FaceLandmarkerResult result = mock(FaceLandmarkerResult.class);
        when(result.faceLandmarks()).thenReturn(Arrays.asList(faces));
        return result;
    }

    /** Stands in for the call into MediaPipe's landmarker. */
    private static final class RecordingDetector implements MediaPipeFaceLandmarker.Detector {
        final List<MPImage> images = new ArrayList<>();
        final List<Long> timestamps = new ArrayList<>();
        final FaceLandmarkerResult result;
        int closes;

        RecordingDetector(FaceLandmarkerResult result) {
            this.result = result;
        }

        @NonNull
        @Override
        public FaceLandmarkerResult detect(@NonNull MPImage image, long timestampMillis) {
            images.add(image);
            timestamps.add(timestampMillis);
            return result;
        }

        @Override
        public void close() {
            closes++;
        }
    }
}
