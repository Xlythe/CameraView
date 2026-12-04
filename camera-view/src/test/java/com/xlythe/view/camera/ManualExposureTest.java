package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** The ISO and exposure time asked for, from what the app fixed and what the camera metered. */
public class ManualExposureTest {
    /** A sixtieth of a second, in nanoseconds. */
    private static final long SIXTIETH = 16_666_667L;

    /** The camera's ranges: ISO 50 to 3200, and 1/8000 s to 1 s. */
    private static final int MIN_ISO = 50;
    private static final int MAX_ISO = 3200;
    private static final long MIN_TIME = 125_000L;
    private static final long MAX_TIME = 1_000_000_000L;

    /** With neither fixed, exposure is the camera's. */
    @Test
    public void neitherFixedIsTheCamerasOwn() {
        assertNull(of(ManualExposure.AUTO_ISO, ManualExposure.AUTO_TIME, 0f));
    }

    /** Both fixed are asked for as they are. */
    @Test
    public void bothFixedAreAskedForAsTheyAre() {
        ManualExposure exposure = of(400, SIXTIETH / 2, 0f);
        assertEquals(400, exposure.iso);
        assertEquals(SIXTIETH / 2, exposure.exposureTimeNanos);
    }

    /** A fixed ISO keeps the light the metering wanted, through the exposure time. */
    @Test
    public void aFixedIsoKeepsTheMeteredLight() {
        // The camera metered ISO 100 at 1/60 s; at ISO 200 that is 1/120 s.
        ManualExposure exposure = of(200, ManualExposure.AUTO_TIME, 0f);
        assertEquals(200, exposure.iso);
        assertEquals(SIXTIETH / 2, exposure.exposureTimeNanos, 1);
    }

    /** A fixed exposure time keeps the light the metering wanted, through the ISO. */
    @Test
    public void aFixedTimeKeepsTheMeteredLight() {
        ManualExposure exposure = of(ManualExposure.AUTO_ISO, SIXTIETH / 4, 0f);
        assertEquals(400, exposure.iso);
        assertEquals(SIXTIETH / 4, exposure.exposureTimeNanos);
    }

    /** Compensation brightens or darkens what is worked out, a stop at a time. */
    @Test
    public void compensationShiftsWhatIsWorkedOut() {
        assertEquals(800, of(ManualExposure.AUTO_ISO, SIXTIETH / 4, 1f).iso);
        assertEquals(200, of(ManualExposure.AUTO_ISO, SIXTIETH / 4, -1f).iso);
    }

    /** What is worked out stays within what the camera takes. */
    @Test
    public void whatIsWorkedOutStaysInRange() {
        assertEquals(MAX_ISO, of(ManualExposure.AUTO_ISO, MIN_TIME, 0f).iso);
        assertEquals(MAX_TIME, of(MIN_ISO / 2, ManualExposure.AUTO_TIME, 10f).exposureTimeNanos);
    }

    /**
     * A long exposure is the picture's: the preview holds its exposure to a frame's time and
     * raises the ISO to make up the light, as far as the camera goes.
     */
    @Test
    public void aLongExposureIsHeldToAFrameInThePreview() {
        ManualExposure picture = of(100, 500_000_000L, 0f);

        ManualExposure preview = picture.withinFrame(SIXTIETH * 2, MAX_ISO);

        assertEquals(SIXTIETH * 2, preview.exposureTimeNanos);
        assertEquals(1500, preview.iso);
        assertEquals(MAX_ISO, of(1000, 500_000_000L, 0f).withinFrame(SIXTIETH * 2, MAX_ISO).iso);
        assertEquals(picture, picture.withinFrame(MAX_TIME, MAX_ISO));
    }

    private static ManualExposure of(int iso, long time, float compensation) {
        return ManualExposure.of(iso, time, 100, SIXTIETH, compensation, MIN_ISO, MAX_ISO,
                MIN_TIME, MAX_TIME);
    }
}
