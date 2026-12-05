package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** How a decoded frame is read for measuring, and how its motion is put back in its pixels. */
public class MeasuredMotionTest {
    /** A frame is read at no more than twice the size it is shrunk to, in either orientation. */
    @Test
    public void aFrameIsSampledAtTwiceTheWorkingSize() {
        assertEquals(1, MeasuredMotion.step(640, 360));
        assertEquals(1, MeasuredMotion.step(320, 180));
        assertEquals(2, MeasuredMotion.step(1280, 720));
        assertEquals(3, MeasuredMotion.step(1920, 1080));
        assertEquals(3, MeasuredMotion.step(1080, 1920));
        assertEquals(6, MeasuredMotion.step(3840, 2160));
    }

    /** A motion measured on a shrunk frame has its shift scaled up, its roll and scale kept. */
    @Test
    public void aMeasuredShiftIsScaledBackToTheFramesPixels() {
        double[] motion = {1.5, -0.25, 0.01, 1.002};
        assertArrayEquals(new double[] {9, -1.5, 0.01, 1.002},
                MeasuredMotion.toStoredPixels(motion, 6), 1e-12);
    }
}
