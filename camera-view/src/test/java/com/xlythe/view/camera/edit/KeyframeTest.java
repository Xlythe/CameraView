package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import android.os.Parcel;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;

/** Items moving over a video by keyframes: where each stands at a moment, and how it eases. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class KeyframeTest {
    private static final float EPSILON = 1e-3f;

    /** A text item at (100, 50), shown from 1 s, sliding right and growing over its first 2 s. */
    private static Overlay sliding(int easing) {
        return Overlay.Builder.text("hello").setCenter(100, 50).setSize(40, 20)
                .setTimeRangeMillis(1000, Overlay.UNSET_TIME)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(100, 50).setScale(1).build(),
                        new Keyframe.Builder(2000).setCenter(300, 150).setScale(3)
                                .setEasing(easing).build()))
                .build();
    }

    @Test
    public void anItemMovesEvenlyBetweenKeyframesTimedFromWhenItShows() {
        Overlay overlay = sliding(Keyframe.EASING_LINEAR);

        Overlay halfway = overlay.at(2000);
        assertEquals(200f, halfway.getCenterX(), EPSILON);
        assertEquals(100f, halfway.getCenterY(), EPSILON);
        assertEquals(2f, halfway.getScale(), EPSILON);

        Overlay quarter = overlay.at(1500);
        assertEquals(150f, quarter.getCenterX(), EPSILON);
        assertEquals(1.5f, quarter.getScale(), EPSILON);
    }

    @Test
    public void anItemHoldsItsFirstAndLastKeyframes() {
        Overlay overlay = sliding(Keyframe.EASING_LINEAR);

        assertEquals(100f, overlay.at(0).getCenterX(), EPSILON);
        assertEquals(100f, overlay.at(1000).getCenterX(), EPSILON);
        assertEquals(300f, overlay.at(3000).getCenterX(), EPSILON);
        assertEquals(300f, overlay.at(60_000).getCenterX(), EPSILON);
        assertEquals(3f, overlay.at(60_000).getScale(), EPSILON);
    }

    @Test
    public void aPoseHasNoKeyframesAndKeepsEverythingElse() {
        Overlay overlay = sliding(Keyframe.EASING_LINEAR);

        Overlay pose = overlay.at(2000);
        assertTrue(pose.getKeyframes().isEmpty());
        assertEquals(overlay.getId(), pose.getId());
        assertEquals("hello", pose.getText().toString());
        assertEquals(40f, pose.getWidth(), 0f);
        assertEquals(1000, pose.getStartMillis());
    }

    @Test
    public void anItemWithoutKeyframesIsItsOwnPose() {
        Overlay still = Overlay.Builder.text("still").setCenter(5, 6).build();
        assertSame(still, still.at(1234));
        assertSame(still, still.atMicros(1_234_567));
    }

    @Test
    public void aMomentBetweenMillisecondsIsEvaluatedAtItsOwnMicrosecond() {
        // Shown from 1 s, sliding 300 units in 3 ms: 100 units a millisecond, 0.1 a microsecond.
        Overlay fast = Overlay.Builder.text("fast").setSize(40, 20)
                .setTimeRangeMillis(1000, Overlay.UNSET_TIME)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(0, 0).build(),
                        new Keyframe.Builder(3).setCenter(300, 0).build()))
                .build();

        assertEquals(150f, fast.atMicros(1_001_500).getCenterX(), EPSILON);
        assertEquals(0.1f, fast.atMicros(1_000_001).getCenterX(), EPSILON);
        assertEquals(299.9f, fast.atMicros(1_002_999).getCenterX(), EPSILON);
        assertEquals("a whole millisecond is the same either way",
                fast.at(1002).getCenterX(), fast.atMicros(1_002_000).getCenterX(), 0f);
        assertEquals("held before the item's first keyframe",
                0f, fast.atMicros(999_999).getCenterX(), 0f);
        assertEquals("held after its last", 300f, fast.atMicros(1_003_001).getCenterX(), 0f);
    }

    @Test
    public void framesOfThirtyAndTwentyNineNinetySevenGetTheirOwnPoses() {
        // 33 333 µs apart, so truncating to milliseconds would lose a third of one each frame.
        Overlay overlay = sliding(Keyframe.EASING_LINEAR);
        for (int frame = 0; frame <= 60; frame++) {
            long thirty = Math.round(frame * 1_000_000 / 30.0);
            long ntsc = Math.round(frame * 1_001_000 / 30.0);
            for (long timeUs : new long[] {thirty, ntsc}) {
                float progress = Math.max(0f, Math.min(1f, (timeUs - 1_000_000) / 2_000_000f));
                assertEquals("at " + timeUs + " µs", 100f + 200f * progress,
                        overlay.atMicros(timeUs).getCenterX(), EPSILON);
                assertEquals(1f + 2f * progress, overlay.atMicros(timeUs).getScale(), EPSILON);
            }
        }
    }

    @Test
    public void aSpringGoesALittlePastAndSettlesByItsKeyframe() {
        assertEquals(0f, Keyframe.ease(Keyframe.EASING_SPRING, 0f), 0f);
        assertEquals(1f, Keyframe.ease(Keyframe.EASING_SPRING, 1f), 0f);
        float peak = 0f;
        float peakAt = 0f;
        for (int step = 0; step <= 1000; step++) {
            float value = Keyframe.ease(Keyframe.EASING_SPRING, step / 1000f);
            if (value > peak) {
                peak = value;
                peakAt = step / 1000f;
            }
        }
        assertTrue("it goes past the keyframe: " + peak, peak > 1.01f);
        assertTrue("but only a little: " + peak, peak < 1.06f);
        assertTrue("past it before the end, at " + peakAt, peakAt < 0.9f);
        assertEquals("nearly at rest a moment before the keyframe",
                1f, Keyframe.ease(Keyframe.EASING_SPRING, 0.98f), 0.005f);
        assertTrue("quicker than linear at first",
                Keyframe.ease(Keyframe.EASING_SPRING, 0.25f) > 0.35f);

        // An item springing 100 units right overshoots to about 103, and arrives on time.
        Overlay springing = Overlay.Builder.text("boing")
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(0, 0).build(),
                        new Keyframe.Builder(1000).setCenter(100, 0)
                                .setEasing(Keyframe.EASING_SPRING).build()))
                .build();
        assertEquals(100f * peak, springing.at(Math.round(peakAt * 1000)).getCenterX(), 0.5f);
        assertEquals(100f, springing.at(1000).getCenterX(), 0f);
    }

    @Test
    public void aSpringKeepsScaleAndOpacityInRange() {
        // Springing down to nearly nothing and to invisible, both carried past their ends.
        Overlay overlay = Overlay.Builder.text("gone")
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setScale(2).setOpacity(1).build(),
                        new Keyframe.Builder(1000).setScale(0.01f).setOpacity(0)
                                .setEasing(Keyframe.EASING_SPRING).build(),
                        new Keyframe.Builder(2000).setOpacity(0).build(),
                        new Keyframe.Builder(3000).setOpacity(1)
                                .setEasing(Keyframe.EASING_SPRING).build()))
                .build();
        float leastScale = Float.MAX_VALUE;
        for (long time = 0; time <= 3000; time += 5) {
            Overlay pose = overlay.at(time);
            leastScale = Math.min(leastScale, pose.getScale());
            assertTrue("a positive scale at " + time, pose.getScale() > 0f);
            assertTrue("opacity within range at " + time, pose.getOpacity() >= 0f
                    && pose.getOpacity() <= 1f);
        }
        assertTrue("the spring did carry the scale down to its floor: " + leastScale,
                leastScale < 0.005f);
    }

    @Test
    public void aKeyframeCopiedKeepsEverythingButWhatIsChanged() {
        Keyframe keyframe = new Keyframe.Builder(750).setCenter(1, 2).setOpacity(0.5f)
                .setEasing(Keyframe.EASING_OUT).build();
        assertEquals(keyframe, new Keyframe.Builder(keyframe).build());

        Keyframe springy = new Keyframe.Builder(keyframe).setEasing(Keyframe.EASING_SPRING)
                .build();
        assertEquals(750, springy.getTimeMillis());
        assertEquals(1f, springy.getCenterX(), 0f);
        assertEquals(2f, springy.getCenterY(), 0f);
        assertEquals(0.5f, springy.getOpacity(), 0f);
        assertTrue("what it left, it still leaves", Float.isNaN(springy.getScale()));
        assertTrue(Float.isNaN(springy.getRotationDegrees()));
        assertEquals(Keyframe.EASING_SPRING, springy.getEasing());
        assertEquals("the original is untouched", Keyframe.EASING_OUT, keyframe.getEasing());
    }

    @Test
    public void isShownAtMicrosAgreesWithTheTimeRangeToTheMicrosecond() {
        Overlay overlay = Overlay.Builder.text("x").setTimeRangeMillis(1000, 2000).build();
        assertFalse(overlay.isShownAtMicros(999_999));
        assertTrue(overlay.isShownAtMicros(1_000_000));
        assertTrue(overlay.isShownAtMicros(1_999_999));
        assertFalse(overlay.isShownAtMicros(2_000_000));
        assertTrue(Overlay.Builder.text("y").build().isShownAtMicros(Long.MAX_VALUE / 2));
    }

    @Test
    public void eachValueFollowsOnlyTheKeyframesThatSetIt() {
        // The opacity is keyed at 0 and 2 s, the middle at 1 s alone, so the middle never moves
        // from it and the opacity passes straight through 1 s.
        Overlay overlay = Overlay.Builder.text("fade").setCenter(10, 20).setRotationDegrees(30)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setOpacity(0).build(),
                        new Keyframe.Builder(1000).setCenter(400, 300).build(),
                        new Keyframe.Builder(2000).setOpacity(1).build()))
                .build();

        assertEquals(0.5f, overlay.at(1000).getOpacity(), EPSILON);
        assertEquals(0.25f, overlay.at(500).getOpacity(), EPSILON);
        assertEquals(400f, overlay.at(0).getCenterX(), EPSILON);
        assertEquals(400f, overlay.at(1500).getCenterX(), EPSILON);
        assertEquals("no keyframe turns it, so it keeps its own turn",
                30f, overlay.at(1500).getRotationDegrees(), EPSILON);
        assertEquals("no keyframe scales it", 1f, overlay.at(1500).getScale(), EPSILON);
    }

    @Test
    public void easingShapesTheWayToTheLaterKeyframe() {
        assertEquals(25f, sliding(Keyframe.EASING_IN).at(2000).getCenterX() - 100f, EPSILON);
        assertEquals(175f, sliding(Keyframe.EASING_OUT).at(2000).getCenterX() - 100f, EPSILON);
        assertEquals(100f, sliding(Keyframe.EASING_IN_OUT).at(2000).getCenterX() - 100f,
                EPSILON);
        // A quarter of the way in time, ease-in-out has gone 4 * 0.25^3 of the way.
        assertEquals(200f * 0.0625f,
                sliding(Keyframe.EASING_IN_OUT).at(1500).getCenterX() - 100f, EPSILON);
    }

    @Test
    public void everyEasingStartsAtZeroAndEndsAtOneWithoutOvershooting() {
        for (int easing : new int[] {Keyframe.EASING_LINEAR, Keyframe.EASING_IN,
                Keyframe.EASING_OUT, Keyframe.EASING_IN_OUT}) {
            assertEquals(0f, Keyframe.ease(easing, 0f), EPSILON);
            assertEquals(1f, Keyframe.ease(easing, 1f), EPSILON);
            float last = 0f;
            for (int step = 1; step <= 100; step++) {
                float value = Keyframe.ease(easing, step / 100f);
                assertTrue("easing " + easing + " goes only forward", value >= last - EPSILON);
                assertTrue(value <= 1f + EPSILON);
                last = value;
            }
        }
    }

    @Test
    public void aTurnIsNotWrappedSoAnItemCanSpin() {
        Overlay spinning = Overlay.Builder.text("spin")
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setRotationDegrees(0).build(),
                        new Keyframe.Builder(1000).setRotationDegrees(720).build()))
                .build();

        assertEquals(180f, spinning.at(250).getRotationDegrees(), EPSILON);
        assertEquals("two full turns in, it is upright again",
                0f, spinning.at(500).getRotationDegrees(), EPSILON);
        assertEquals(270f, spinning.at(875).getRotationDegrees(), EPSILON);
    }

    @Test
    public void keyframesAreSortedAndTwoAtOneTimeAreRefused() {
        Keyframe late = new Keyframe.Builder(2000).setOpacity(1).build();
        Keyframe early = new Keyframe.Builder(0).setOpacity(0).build();
        Overlay overlay = Overlay.Builder.text("x")
                .setKeyframes(Arrays.asList(late, early)).build();
        assertEquals(Arrays.asList(early, late), overlay.getKeyframes());

        assertThrows(IllegalArgumentException.class, () -> Overlay.Builder.text("x")
                .setKeyframes(Arrays.asList(early, new Keyframe.Builder(0).setScale(2).build())));
    }

    @Test
    public void keyframesRefuseValuesAnItemCannotHave() {
        assertThrows(IllegalArgumentException.class, () -> new Keyframe.Builder(-1));
        assertThrows(IllegalArgumentException.class,
                () -> new Keyframe.Builder(0).setScale(0));
        assertThrows(IllegalArgumentException.class,
                () -> new Keyframe.Builder(0).setOpacity(1.5f));
        assertThrows(IllegalArgumentException.class,
                () -> new Keyframe.Builder(0).setCenter(Float.NaN, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new Keyframe.Builder(0).setRotationDegrees(Float.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class,
                () -> Overlay.Builder.text("x").setOpacity(-0.1f));
    }

    @Test
    public void aKeyframeLeavesWhatItDoesNotSet() {
        Keyframe keyframe = new Keyframe.Builder(500).setScale(2).build();
        assertEquals(500, keyframe.getTimeMillis());
        assertEquals(2f, keyframe.getScale(), 0f);
        assertTrue(Float.isNaN(keyframe.getCenterX()));
        assertTrue(Float.isNaN(keyframe.getCenterY()));
        assertTrue(Float.isNaN(keyframe.getRotationDegrees()));
        assertTrue(Float.isNaN(keyframe.getOpacity()));
        assertEquals(Keyframe.EASING_LINEAR, keyframe.getEasing());
        assertEquals(keyframe, new Keyframe.Builder(500).setScale(2).build());
        assertEquals(keyframe.hashCode(), new Keyframe.Builder(500).setScale(2).build().hashCode());
        assertNotEquals(keyframe, new Keyframe.Builder(500).setScale(2)
                .setEasing(Keyframe.EASING_OUT).build());
    }

    @Test
    public void opacityAndKeyframesSurviveAParcel() {
        Overlay overlay = new Overlay.Builder(sliding(Keyframe.EASING_OUT)).setOpacity(0.5f)
                .build();
        Overlay image = Overlay.Builder.image(Uri.parse("content://stickers/star"), "image/png")
                .setKeyframes(Collections.singletonList(
                        new Keyframe.Builder(10).setRotationDegrees(-45).build()))
                .build();
        for (Overlay item : new Overlay[] {overlay, image}) {
            Parcel parcel = Parcel.obtain();
            item.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            Overlay read = Overlay.CREATOR.createFromParcel(parcel);
            parcel.recycle();
            assertEquals(item, read);
            assertEquals(item.getKeyframes(), read.getKeyframes());
            assertEquals(item.getOpacity(), read.getOpacity(), 0f);
        }
        Overlay base = sliding(Keyframe.EASING_OUT);
        assertEquals(base, new Overlay.Builder(base).build());
        assertNotEquals(base, new Overlay.Builder(base).setOpacity(0.5f).build());
        assertNotEquals(base, new Overlay.Builder(base)
                .setKeyframes(Collections.<Keyframe>emptyList()).build());
    }
}
