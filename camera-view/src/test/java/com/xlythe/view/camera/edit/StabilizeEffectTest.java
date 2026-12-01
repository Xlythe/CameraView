package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.xlythe.view.camera.RecordedMotion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;

/**
 * Which of a recording's frames each arriving frame is, and which way up it arrives, as the
 * effect that steadies it works them out. The drawing itself needs GL and runs on a device.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class StabilizeEffectTest {
    /** A recording's frames, 33 ms apart from 10 ms in, with one dropped at 110 ms. */
    private static final long[] FRAMES = {10_000, 43_333, 76_667, 143_333, 176_667, 210_000};

    @Test
    public void theFirstFrameToArriveIsTheClipsFirst() {
        assertEquals(0, StabilizeEffect.firstFrameFrom(FRAMES, 0));
        assertEquals(1, StabilizeEffect.firstFrameFrom(FRAMES, 20_000));
        assertEquals(3, StabilizeEffect.firstFrameFrom(FRAMES, 100_000));
        // A clip that starts after the last frame has only that one.
        assertEquals(5, StabilizeEffect.firstFrameFrom(FRAMES, 1_000_000));
    }

    @Test
    public void laterFramesFollowOnTheRecordingsClock() {
        // Arriving from 5 s on media3's clock, wherever the composition put the clip.
        long first = 5_000_000;
        assertEquals(1, StabilizeEffect.frameAt(FRAMES, 1, first, first, 1));
        assertEquals(2, StabilizeEffect.frameAt(FRAMES, 1, first, first + 33_334, 1));
        // The dropped frame's place goes to whichever neighbour is nearer.
        assertEquals(3, StabilizeEffect.frameAt(FRAMES, 1, first, first + 100_000, 1));
        assertEquals(2, StabilizeEffect.frameAt(FRAMES, 1, first, first + 60_000, 1));
        // Played twice as fast, each arriving microsecond is two of the recording's.
        assertEquals(3, StabilizeEffect.frameAt(FRAMES, 1, first, first + 50_000, 2));
        // Nothing past either end.
        assertEquals(5, StabilizeEffect.frameAt(FRAMES, 1, first, first + 10_000_000, 1));
        assertEquals(0, StabilizeEffect.frameAt(FRAMES, 1, first, first - 1_000_000, 1));
    }

    @Test
    public void aPictureArrivesUprightWhereItsSizeIsSwapped() {
        RecordedMotion portrait = motion(1280, 720, 90);
        assertEquals(90, StabilizeEffect.arrivalTurn(portrait, 720, 1280));
        assertEquals(0, StabilizeEffect.arrivalTurn(portrait, 1280, 720));
        assertEquals(-1, StabilizeEffect.arrivalTurn(portrait, 640, 480));
        RecordedMotion upsideDown = motion(1280, 720, 180);
        assertEquals(180, StabilizeEffect.arrivalTurn(upsideDown, 1280, 720));
        assertEquals(0, StabilizeEffect.arrivalTurn(motion(1280, 720, 0), 1280, 720));
    }

    @Test
    public void theEffectIsNeverANoOp() {
        StabilizeEffect effect = new StabilizeEffect(new File("clip.mp4"), 1_000_000, 2);
        assertFalse(effect.isNoOp(1920, 1080));
        assertEquals(1_000_000, effect.getStartUs());
        assertEquals(2, effect.getSpeed(), 0);
    }

    private static RecordedMotion motion(int width, int height, int rotation) {
        return RecordedMotion.of(new long[] {0, 5_000}, new double[][] {{0, 0, 0}, {0, 0, 0}},
                FRAMES, 1, width, height, rotation, 27, false, false);
    }
}
