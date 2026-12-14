package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.graphics.Rect;
import android.util.Size;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The part of a stream that shows what the preview shows, worked out on a 4000x3000 sensor
 * turned a quarter to stand upright, through a full-screen view on a 1080x2340 phone.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 21)
public class ShownPartTest {
    /** The sensor's active array, 4:3 as most phones' are. */
    private static final Rect SENSOR = new Rect(0, 0, 4000, 3000);
    /** A preview stream of a 20:9 screen's shape. */
    private static final Size WIDE_PREVIEW = new Size(2400, 1080);
    /** A 16:9 stream, the shape most recordings are made at. */
    private static final Size HD = new Size(1920, 1080);

    /** A 16:9 stream holds more than a 20:9 preview shows, so it is cut to what that shows. */
    @Test
    public void aStreamWiderThanThePreviewShowsIsCutToIt() {
        assertEquals(new Rect(24, 108, 1896, 972),
                ShownPart.of(HD, WIDE_PREVIEW, SENSOR, 90, 1080, 2340));
    }

    /** The preview stream itself loses only what the view cuts off it. */
    @Test
    public void thePreviewStreamLosesWhatTheViewCutsOff() {
        assertEquals(new Rect(30, 0, 2370, 1080),
                ShownPart.of(WIDE_PREVIEW, WIDE_PREVIEW, SENSOR, 90, 1080, 2340));
    }

    /** Streams of the preview's shape keep what the view's shape keeps, as before. */
    @Test
    public void aStreamOfThePreviewsShapeIsCutToTheView() {
        assertEquals(new Rect(0, 97, 1920, 983),
                ShownPart.of(HD, HD, SENSOR, 90, 1080, 2340));
    }

    /** Where the stream shows just what the preview shows, it is kept whole. */
    @Test
    public void aStreamShowingWhatThePreviewShowsIsWhole() {
        assertNull(ShownPart.of(HD, HD, SENSOR, 90, 1080, 1920));
    }

    /**
     * A stream that holds less than the preview shows keeps the largest part of it in the view's
     * shape: a 16:9 stream through a 4:3 view shows less than a 4:3 preview, and has to.
     */
    @Test
    public void aStreamHoldingLessThanThePreviewShowsKeepsTheViewsShape() {
        assertEquals(new Rect(240, 0, 1680, 1080),
                ShownPart.of(HD, new Size(1440, 1080), SENSOR, 90, 1080, 1440));
    }

    /** Without the sensor's shape, the stream is cut to the view's shape alone. */
    @Test
    public void withoutTheSensorsShapeTheViewsShapeIsKept() {
        assertEquals(new Rect(0, 97, 1920, 983),
                ShownPart.of(HD, WIDE_PREVIEW, null, 90, 1080, 2340));
    }

    /** A landscape view with the sensor upright is turned no further. */
    @Test
    public void aViewTheSensorsWayUpIsNotTurned() {
        assertEquals(new Rect(24, 108, 1896, 972),
                ShownPart.of(HD, WIDE_PREVIEW, SENSOR, 0, 2340, 1080));
    }
}
