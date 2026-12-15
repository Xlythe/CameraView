package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.mediapipe.tasks.components.containers.Category;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Collections;

/**
 * camera-compose's portrait detectors say what the app has, and read MediaPipe's handedness as
 * the person's own hand. The detectors themselves don't run off a device: camera-compose's
 * device tests hold them to its fixture pictures.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 24)
public class PortraitReadersTest {
    @Test
    public void mlKitsDetectorsAreFoundWhereTheAppHasThem() {
        assertTrue(PortraitReaders.hasFaceDetector());
        assertTrue(PortraitReaders.hasSegmenter());
    }

    @Test
    public void handsWithoutTheGestureModelAreMissing() {
        // The tests have MediaPipe's vision tasks, but no gesture model in their assets.
        assertEquals(PortraitReaders.HANDS_MISSING,
                PortraitReaders.handAvailability(RuntimeEnvironment.getApplication()));
    }

    @Test
    public void mediaPipesHandednessIsThePersonsOwnHand() {
        assertEquals(0f, PortraitReaders.Hands.side(
                Collections.singletonList(Category.create(0.9f, 0, "Left", "Left"))), 0f);
        assertEquals(1f, PortraitReaders.Hands.side(
                Collections.singletonList(Category.create(0.9f, 1, "Right", "Right"))), 0f);
    }

    @Test
    public void aHandMediaPipeDoesNotNameHasNoSide() {
        assertEquals(-1f, PortraitReaders.Hands.side(null), 0f);
        assertEquals(-1f, PortraitReaders.Hands.side(Collections.emptyList()), 0f);
    }
}
