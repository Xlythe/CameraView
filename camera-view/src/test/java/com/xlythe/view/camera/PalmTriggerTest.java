package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * A palm counts once it has been held up for a moment, through the odd frame the model misses
 * it in, and once reported is not reported again until it has come down.
 */
public class PalmTriggerTest {
    /** A frame every 33 ms, as at 30 frames a second. */
    private static final long FRAME = 33;

    private final PalmTrigger trigger = new PalmTrigger();

    @Test
    public void aPalmHeldForAMomentIsReportedOnceItsUp() {
        assertEquals("reported when the moment is up", PalmTrigger.HOLD_MILLIS,
                firstReport(true, 0, PalmTrigger.HOLD_MILLIS + 2 * FRAME), FRAME);
        assertEquals("and only once while it stays up", -1, firstReport(true, 600, 5_000));
    }

    @Test
    public void aWaveIsNotAPalmTimer() {
        for (long start = 0; start < 5_000; start += 500) {
            // Up for a quarter of a second, then down for a quarter.
            assertEquals(-1, firstReport(true, start, start + 250));
            assertEquals(-1, firstReport(false, start + 250, start + 500));
        }
    }

    @Test
    public void aFrameTheModelMissesTheHandInDoesNotRestartTheHold() {
        firstReport(true, 0, 300);
        assertFalse(trigger.onFrame(false, 300 + FRAME));

        long reported = firstReport(true, 300 + 2 * FRAME, 1_000);

        assertEquals("held since the first frame", PalmTrigger.HOLD_MILLIS, reported, FRAME);
    }

    @Test
    public void aLongerGapStartsTheHoldAgain() {
        firstReport(true, 0, 300);
        firstReport(false, 300, 700);

        long reported = firstReport(true, 700, 2_000);

        assertEquals("held since 700", 700 + PalmTrigger.HOLD_MILLIS, reported, FRAME);
    }

    @Test
    public void thePalmHasToComeDownBeforeTheNextIsReported() {
        firstReport(true, 0, 600);
        // Missed for a few frames, but not for long enough to have come down.
        firstReport(false, 600, 900);
        assertEquals("the same hand", -1, firstReport(true, 900, 2_000));

        firstReport(false, 2_000, 2_700);
        long reported = firstReport(true, 2_700, 4_000);

        assertEquals("down for long enough, and raised again", 2_700 + PalmTrigger.HOLD_MILLIS,
                reported, FRAME);
    }

    @Test
    public void framesThatStopAndStartAgainDoNotCountAsAHold() {
        trigger.onFrame(true, 0);

        assertFalse("seen again after a long pause: a new hold", trigger.onFrame(true, 5_000));
    }

    /**
     * Feeds a frame every {@link #FRAME} from one time to before another.
     *
     * @return when the first report came, or -1 for none
     */
    private long firstReport(boolean palm, long from, long to) {
        long reported = -1;
        for (long t = from; t < to; t += FRAME) {
            if (trigger.onFrame(palm, t) && reported < 0) {
                reported = t;
            }
        }
        return reported;
    }
}
