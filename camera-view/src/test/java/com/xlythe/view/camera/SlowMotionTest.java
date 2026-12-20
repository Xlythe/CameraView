package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.util.Range;
import android.util.Size;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Which frame rates a camera's high-speed ranges offer, which range records each, and which size,
 * with the ranges and sizes a Galaxy S25 Ultra's back camera publishes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class SlowMotionTest {
    /** The S25 Ultra's back camera, each rate both free to drop and held, in its own order. */
    private static final List<Range<Integer>> S25_RANGES = Arrays.asList(
            new Range<>(30, 120), new Range<>(120, 120), new Range<>(30, 240),
            new Range<>(240, 240));

    /** Its sizes at 120: 1080p, a wide 1080p and 720p. */
    private static final List<Size> S25_SIZES_AT_120 = Arrays.asList(
            new Size(1920, 1080), new Size(1920, 824), new Size(1280, 720));

    /** Each rate the ranges reach is offered once, slowest first. */
    @Test
    public void eachRateIsOfferedOnceSlowestFirst() {
        assertEquals(Arrays.asList(120, 240), SlowMotion.frameRates(S25_RANGES));
    }

    /** A rate no faster than twice playback is not slow motion, and is not offered. */
    @Test
    public void aRateNearPlaybackIsNotOffered() {
        assertEquals(Collections.singletonList(120), SlowMotion.frameRates(Arrays.asList(
                new Range<>(30, 30), new Range<>(15, 60), new Range<>(120, 120))));
    }

    /** A camera that publishes nothing offers nothing. */
    @Test
    public void nothingPublishedOffersNothing() {
        assertTrue(SlowMotion.frameRates(null).isEmpty());
        assertTrue(SlowMotion.frameRates(Collections.emptyList()).isEmpty());
    }

    /** The offered list cannot be changed by whoever is handed it. */
    @Test(expected = UnsupportedOperationException.class)
    public void theOfferedRatesCannotBeChanged() {
        SlowMotion.frameRates(S25_RANGES).add(960);
    }

    /**
     * A rate is recorded through the range held at it, not the one free to drop below it, which
     * would write a dim scene as if every frame came on time.
     */
    @Test
    public void aRateIsRecordedThroughTheRangeHeldAtIt() {
        assertEquals(new Range<>(240, 240), SlowMotion.rangeFor(S25_RANGES, 240));
        assertEquals(new Range<>(120, 120), SlowMotion.rangeFor(S25_RANGES, 120));
    }

    /** Where no range holds the rate, the narrowest that reaches it. */
    @Test
    public void withoutAHeldRangeTheNarrowestReachingOne() {
        assertEquals(new Range<>(60, 120), SlowMotion.rangeFor(Arrays.asList(
                new Range<>(30, 120), new Range<>(60, 120)), 120));
    }

    /** A rate the camera does not reach has no range. */
    @Test
    public void anUnpublishedRateHasNoRange() {
        assertNull(SlowMotion.rangeFor(S25_RANGES, 480));
        assertNull(SlowMotion.rangeFor(null, 120));
    }

    /**
     * 120 is run at the 240 the S25 holds at the same size, which keeps every second frame: run
     * at 120, its frames come four at a time.
     */
    @Test
    public void aRateIsRunAtTheRangeHeldAtTwiceIt() {
        assertEquals(new Range<>(240, 240), SlowMotion.fasterRangeFor(S25_RANGES, 120));
    }

    /** The fastest rate has nothing faster to run at. */
    @Test
    public void theFastestRateRunsAsItIs() {
        assertNull(SlowMotion.fasterRangeFor(S25_RANGES, 240));
    }

    /**
     * Only a range held at a whole multiple counts, whose kept frames come evenly, and the
     * smallest multiple wins: a range free to drop, or 180 for 120, would not keep them even.
     */
    @Test
    public void onlyAHeldWholeMultipleCountsAndTheSmallestWins() {
        assertNull(SlowMotion.fasterRangeFor(Arrays.asList(
                new Range<>(30, 240), new Range<>(180, 180)), 120));
        assertEquals(new Range<>(240, 240), SlowMotion.fasterRangeFor(Arrays.asList(
                new Range<>(480, 480), new Range<>(240, 240), new Range<>(360, 360)), 120));
        assertEquals(new Range<>(360, 360), SlowMotion.fasterRangeFor(Arrays.asList(
                new Range<>(480, 480), new Range<>(360, 360)), 120));
        assertNull(SlowMotion.fasterRangeFor(null, 120));
    }

    /** The largest size the quality allows. */
    @Test
    public void theLargestSizeTheQualityAllows() {
        assertEquals(new Size(1920, 1080),
                SlowMotion.sizeFor(S25_SIZES_AT_120, CameraView.Quality.MAX));
        assertEquals(new Size(1920, 1080),
                SlowMotion.sizeFor(S25_SIZES_AT_120, CameraView.Quality.HIGH));
        assertEquals(new Size(1280, 720),
                SlowMotion.sizeFor(S25_SIZES_AT_120, CameraView.Quality.MEDIUM));
    }

    /** And the smallest where the quality allows none of them. */
    @Test
    public void theSmallestWhereTheQualityAllowsNone() {
        assertEquals(new Size(1280, 720),
                SlowMotion.sizeFor(S25_SIZES_AT_120, CameraView.Quality.LOW));
    }

    /** A size is measured along its short side, so a tall one is allowed the same as a wide one. */
    @Test
    public void aSizeIsMeasuredAlongItsShortSide() {
        assertEquals(new Size(720, 1280), SlowMotion.sizeFor(Arrays.asList(
                new Size(1080, 1920), new Size(720, 1280)), CameraView.Quality.MEDIUM));
    }

    /** No sizes, no size. */
    @Test
    public void noSizesNoSize() {
        assertNull(SlowMotion.sizeFor(null, CameraView.Quality.HIGH));
        assertNull(SlowMotion.sizeFor(Collections.emptyList(), CameraView.Quality.HIGH));
    }
}
