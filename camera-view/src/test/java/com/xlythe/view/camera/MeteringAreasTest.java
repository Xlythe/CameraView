package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

/** Where auto-exposure meters for each way of metering, in the coordinates focus() takes. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MeteringAreasTest {
    /** A tap's metering area, off to the upper left. */
    private static final Rect TAPPED = new Rect(-600, -500, -400, -300);

    /** The whole frame leaves metering to the camera, except where a tap asked, as it always did. */
    @Test
    public void theWholeFrameIsTheCamerasOwnOrTheTappedPoint() {
        assertTrue(MeteringAreas.forMetering(CameraView.Metering.MATRIX, null, 1).isEmpty());

        List<MeteringAreas.Area> tapped =
                MeteringAreas.forMetering(CameraView.Metering.MATRIX, TAPPED, 1);
        assertEquals(1, tapped.size());
        assertEquals(TAPPED, tapped.get(0).rect);
        assertEquals(MeteringAreas.MAX_WEIGHT, tapped.get(0).weight);
    }

    /**
     * Centre-weighted favours the middle 40%, with the whole frame behind it at a tenth of the
     * weight where the camera takes a second region, whatever was tapped.
     */
    @Test
    public void centreWeightedFavoursTheMiddle() {
        List<MeteringAreas.Area> one =
                MeteringAreas.forMetering(CameraView.Metering.CENTER_WEIGHTED, TAPPED, 1);
        assertEquals(1, one.size());
        assertEquals(new Rect(-400, -400, 400, 400), one.get(0).rect);
        assertEquals(MeteringAreas.MAX_WEIGHT, one.get(0).weight);

        List<MeteringAreas.Area> two =
                MeteringAreas.forMetering(CameraView.Metering.CENTER_WEIGHTED, TAPPED, 3);
        assertEquals(2, two.size());
        assertEquals(new Rect(-1000, -1000, 1000, 1000), two.get(1).rect);
        assertEquals(MeteringAreas.MAX_WEIGHT / 10, two.get(1).weight);
    }

    /** A spot is small, on the tapped point, or the middle before any tap. */
    @Test
    public void aSpotIsOnTheTappedPoint() {
        List<MeteringAreas.Area> middle =
                MeteringAreas.forMetering(CameraView.Metering.SPOT, null, 1);
        assertEquals(new Rect(-40, -40, 40, 40), middle.get(0).rect);

        List<MeteringAreas.Area> tapped =
                MeteringAreas.forMetering(CameraView.Metering.SPOT, TAPPED, 2);
        assertEquals(1, tapped.size());
        assertEquals(TAPPED.centerX(), tapped.get(0).rect.centerX());
        assertEquals(TAPPED.centerY(), tapped.get(0).rect.centerY());
        assertEquals(80, tapped.get(0).rect.width());
    }

    /** A spot by an edge is moved in rather than cut off. */
    @Test
    public void aSpotByAnEdgeStaysWhole() {
        Rect corner = new Rect(900, 950, 1000, 1000);

        Rect spot = MeteringAreas.forMetering(CameraView.Metering.SPOT, corner, 1).get(0).rect;

        // Its centre, (950, 975), is held 40 in from the edges.
        assertEquals(new Rect(910, 920, 990, 1000), spot);
    }

    /** A camera that takes no regions is left to meter as it does by itself. */
    @Test
    public void aCameraWithoutRegionsGetsNone() {
        for (CameraView.Metering metering : CameraView.Metering.values()) {
            assertTrue(metering.name(),
                    MeteringAreas.forMetering(metering, TAPPED, 0).isEmpty());
        }
    }
}
