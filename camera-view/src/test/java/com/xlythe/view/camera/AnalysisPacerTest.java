package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** How often framing analysis looks at a frame, and how a capture holds it off. */
public class AnalysisPacerTest {
    /** Frames arrive this far apart, as at 30 frames a second. */
    private static final long FRAME_MILLIS = 33;

    @Test
    public void aQuickAnalysisRunsFiveTimesASecond() {
        assertEquals(5, analysesOverOneSecond(new AnalysisPacer(), 10));
    }

    @Test
    public void aSlowerAnalysisWaitsFiveTimesItsLength() {
        AnalysisPacer pacer = new AnalysisPacer();
        analysesOverOneSecond(pacer, 60);
        assertEquals(300, pacer.getIntervalMillis());
    }

    @Test
    public void aSlowAnalysisTakesNoMoreThanAFifthOfTheTime() {
        AnalysisPacer pacer = new AnalysisPacer();
        assertEquals("the first frame goes at once", 1, analysesOverOneSecond(pacer, 300));
        assertEquals(1500, pacer.getIntervalMillis());
    }

    @Test
    public void evenTheSlowestAnalysisRunsEveryTwoSeconds() {
        AnalysisPacer pacer = new AnalysisPacer();
        analysesOverOneSecond(pacer, 900);
        assertEquals(AnalysisPacer.MAX_INTERVAL_MILLIS, pacer.getIntervalMillis());
    }

    @Test
    public void analysisSpeedsUpAgainAsThePhoneDoes() {
        AnalysisPacer pacer = new AnalysisPacer();
        pacer.shouldAnalyze(0);
        pacer.onAnalyzed(0, 300);
        assertEquals(1500, pacer.getIntervalMillis());
        pacer.shouldAnalyze(1500);
        pacer.onAnalyzed(1500, 1510);
        assertEquals(AnalysisPacer.MIN_INTERVAL_MILLIS, pacer.getIntervalMillis());
    }

    @Test
    public void nothingIsAnalyzedWhileACaptureHoldsItOff() {
        AnalysisPacer pacer = new AnalysisPacer();
        assertTrue(pacer.shouldAnalyze(0));
        pacer.onAnalyzed(0, 10);
        pacer.hold(50, AnalysisPacer.MAX_HOLD_MILLIS);
        for (long now = 50; now < 2000; now += FRAME_MILLIS) {
            assertFalse("at " + now, pacer.shouldAnalyze(now));
        }
    }

    @Test
    public void analysisWaitsOneIntervalAfterTheCaptureEnds() {
        AnalysisPacer pacer = new AnalysisPacer();
        pacer.shouldAnalyze(0);
        pacer.onAnalyzed(0, 10);
        pacer.hold(50, AnalysisPacer.MAX_HOLD_MILLIS);
        pacer.release(1000);
        assertFalse(pacer.shouldAnalyze(1000 + AnalysisPacer.MIN_INTERVAL_MILLIS - 1));
        assertTrue(pacer.shouldAnalyze(1000 + AnalysisPacer.MIN_INTERVAL_MILLIS));
    }

    @Test
    public void everyCaptureMustEndBeforeAnalysisGoesOn() {
        AnalysisPacer pacer = new AnalysisPacer();
        pacer.hold(0, AnalysisPacer.MAX_HOLD_MILLIS);
        pacer.hold(10, AnalysisPacer.MAX_HOLD_MILLIS);
        pacer.release(100);
        assertFalse(pacer.shouldAnalyze(1000));
        pacer.release(1000);
        assertTrue(pacer.shouldAnalyze(1000 + AnalysisPacer.MIN_INTERVAL_MILLIS));
    }

    @Test
    public void aHoldNeverGivenBackRunsOut() {
        AnalysisPacer pacer = new AnalysisPacer();
        pacer.hold(0, AnalysisPacer.MAX_HOLD_MILLIS);
        assertFalse(pacer.shouldAnalyze(AnalysisPacer.MAX_HOLD_MILLIS - 1));
        assertFalse(pacer.shouldAnalyze(AnalysisPacer.MAX_HOLD_MILLIS));
        assertTrue(pacer.shouldAnalyze(
                AnalysisPacer.MAX_HOLD_MILLIS + AnalysisPacer.MIN_INTERVAL_MILLIS));
        // A release arriving late changes nothing.
        pacer.release(AnalysisPacer.MAX_HOLD_MILLIS + 1000);
        pacer.onAnalyzed(0, 0);
        assertTrue(pacer.shouldAnalyze(AnalysisPacer.MAX_HOLD_MILLIS + 1000
                + AnalysisPacer.MIN_INTERVAL_MILLIS));
    }

    @Test
    public void aShortHoldTakenDuringALongerOneDoesNotCutItShort() {
        AnalysisPacer pacer = new AnalysisPacer();
        pacer.hold(0, 3000);
        pacer.hold(100, 500);
        pacer.release(100);
        assertFalse(pacer.shouldAnalyze(2000));
        assertTrue(pacer.shouldAnalyze(3000 + AnalysisPacer.MIN_INTERVAL_MILLIS));
    }

    @Test
    public void aHoldForAMomentNeedsNoRelease() {
        AnalysisPacer pacer = new AnalysisPacer();
        pacer.hold(0, 1000);
        assertFalse(pacer.shouldAnalyze(999));
        assertTrue(pacer.shouldAnalyze(1000 + AnalysisPacer.MIN_INTERVAL_MILLIS));
    }

    @Test
    public void aReleaseWithNoHoldIsIgnored() {
        AnalysisPacer pacer = new AnalysisPacer();
        pacer.release(0);
        assertTrue(pacer.shouldAnalyze(0));
    }

    /**
     * Feeds a second of frames, each analysis taking this long on the frame thread, which
     * receives no frames meanwhile, and counts the analyses.
     */
    private static int analysesOverOneSecond(AnalysisPacer pacer, long analysisMillis) {
        int count = 0;
        long now = 0;
        while (now < 1000) {
            if (pacer.shouldAnalyze(now)) {
                count++;
                pacer.onAnalyzed(now, now + analysisMillis);
                now += analysisMillis;
            }
            now += FRAME_MILLIS;
        }
        return count;
    }

    @Test
    public void aHoldIsHeldUntilGivenBackOrRunOut() {
        AnalysisPacer pacer = new AnalysisPacer();
        assertFalse(pacer.isHeld(0));

        pacer.hold(100, AnalysisPacer.MAX_HOLD_MILLIS);
        assertTrue(pacer.isHeld(150));
        assertFalse("run out", pacer.isHeld(100 + AnalysisPacer.MAX_HOLD_MILLIS));

        pacer.release(200);
        assertFalse(pacer.isHeld(250));
    }
}
