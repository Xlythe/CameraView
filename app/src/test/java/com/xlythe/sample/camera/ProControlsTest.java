package com.xlythe.sample.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Locale;

/** What the pro panel's sliders move through, and how its tabs write their values. */
public class ProControlsTest {
    /** A slider moves only through the stops the camera can take. */
    @Test
    public void theStopsAreThoseWithinTheCamerasRange() {
        assertArrayEquals(new int[] {100, 125, 160, 200},
                ProControls.stopsWithin(ProControls.ISO_STOPS, 100, 200));
        // Shutter speeds as fractions of a second: 1/1000 s to 1/250 s.
        assertArrayEquals(new int[] {1000, 500, 250},
                ProControls.stopsWithin(ProControls.SHUTTER_STOPS, 250, 1000));
        assertArrayEquals(new int[0], ProControls.stopsWithin(ProControls.ISO_STOPS, 0, 0));
    }

    /** A value between stops starts the slider at the nearest. */
    @Test
    public void aValueStartsAtTheNearestStop() {
        int[] stops = {100, 200, 400, 800};
        assertEquals(0, ProControls.nearest(stops, 0));
        assertEquals(1, ProControls.nearest(stops, 250));
        assertEquals(3, ProControls.nearest(stops, 3200));
    }

    /** Values read as photographers write them. */
    @Test
    public void valuesReadAsPhotographersWriteThem() {
        Locale.setDefault(Locale.US);
        assertEquals("0", ProControls.formatEv(0, 1 / 3f));
        assertEquals("+0.7", ProControls.formatEv(2, 1 / 3f));
        assertEquals("-1.0", ProControls.formatEv(-6, 1 / 6f));
        assertEquals("1/125", ProControls.formatShutter(8_000_000));
        assertEquals("2s", ProControls.formatShutter(2_000_000_000L));
        assertEquals("∞", ProControls.formatDistance(0));
        assertEquals("50cm", ProControls.formatDistance(2));
        assertEquals("2.0m", ProControls.formatDistance(0.5f));
    }
}
