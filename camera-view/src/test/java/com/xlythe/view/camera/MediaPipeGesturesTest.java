package com.xlythe.view.camera;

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
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizerResult;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * MediaPipe's gestures become one answer: whether any hand's likeliest gesture is an open palm
 * the model is sure of. The recognizer loads a native library as its class loads, so its results
 * are mocked and handed back from a stand-in for the call into it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MediaPipeGesturesTest {
    @Test
    public void aSureOpenPalmCounts() {
        assertTrue(MediaPipeGestures.hasOpenPalm(result(
                Arrays.asList(category("Open_Palm", 0.9f), category("None", 0.1f)))));
    }

    @Test
    public void anUnsureOneDoesNot() {
        assertFalse(MediaPipeGestures.hasOpenPalm(result(
                Collections.singletonList(category("Open_Palm", 0.5f)))));
    }

    @Test
    public void onlyTheLikeliestGestureOfAHandCounts() {
        assertFalse("a fist, listed after the palm it outscores",
                MediaPipeGestures.hasOpenPalm(result(Arrays.asList(
                        category("Open_Palm", 0.61f), category("Closed_Fist", 0.7f)))));
    }

    @Test
    public void anyHandWillDo() {
        assertTrue(MediaPipeGestures.hasOpenPalm(result(
                Collections.singletonList(category("Thumb_Up", 0.9f)),
                Collections.singletonList(category("Open_Palm", 0.8f)))));
    }

    @Test
    public void noHandIsNoPalm() {
        assertFalse(MediaPipeGestures.hasOpenPalm(result()));
        assertFalse("a hand with no gesture", MediaPipeGestures.hasOpenPalm(
                result(Collections.<Category>emptyList())));
    }

    @Test
    public void thePictureAndItsTimeReachTheModel() {
        Bitmap picture = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888);
        List<MPImage> images = new ArrayList<>();
        List<Long> times = new ArrayList<>();
        int[] closes = new int[1];
        MediaPipeGestures gestures = new MediaPipeGestures(new MediaPipeGestures.Call() {
            @NonNull
            @Override
            public GestureRecognizerResult recognize(@NonNull MPImage image, long time) {
                images.add(image);
                times.add(time);
                return result(Collections.singletonList(category("Open_Palm", 0.95f)));
            }

            @Override
            public void close() {
                closes[0]++;
            }
        });

        assertTrue(gestures.hasOpenPalm(picture, 77L));
        gestures.close();

        assertSame(picture, BitmapExtractor.extract(images.get(0)));
        assertEquals(77L, times.get(0).longValue());
        assertFalse("left for the caller to recycle", picture.isRecycled());
        assertEquals(1, closes[0]);
    }

    private static Category category(String name, float score) {
        return Category.create(score, 0, name, name);
    }

    @SafeVarargs
    private static GestureRecognizerResult result(List<Category>... hands) {
        GestureRecognizerResult result = mock(GestureRecognizerResult.class);
        when(result.gestures()).thenReturn(Arrays.asList(hands));
        return result;
    }
}
