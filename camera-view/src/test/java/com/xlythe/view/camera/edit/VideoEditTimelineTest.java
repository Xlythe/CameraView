package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;

import android.util.Pair;

import androidx.annotation.OptIn;
import androidx.media3.common.OverlaySettings;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;

/**
 * The layout of a crossfaded join: clips of 4 s, 2 s and 3 s fading over 0.5 s, which start at
 * 0, 3.5 and 5 s and end the output at 8 s. The odd clip is on the layer beneath.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@OptIn(markerClass = UnstableApi.class)
public class VideoEditTimelineTest {
    private static final float EPSILON = 1e-4f;

    private final VideoEditTimeline timeline =
            VideoEditTimeline.of(new long[] {4_000_000, 2_000_000, 3_000_000}, 500_000);

    @Test
    public void eachClipStartsACrossfadeBeforeTheOneBeforeItEnds() {
        assertEquals(3, timeline.clipCount());
        assertEquals(500_000, timeline.crossfadeUs());
        assertEquals(0, timeline.startUs(0));
        assertEquals(3_500_000, timeline.startUs(1));
        assertEquals(5_000_000, timeline.startUs(2));
        assertEquals(8_000_000, timeline.totalUs());
    }

    @Test
    public void clipsAlternateLayersWithGapsBetween() {
        assertEquals(0, VideoEditTimeline.layerOf(0));
        assertEquals(1, VideoEditTimeline.layerOf(1));
        assertEquals(0, VideoEditTimeline.layerOf(2));

        assertEquals(0, timeline.gapBeforeUs(0));
        assertEquals("the layer beneath waits for the first clip",
                3_500_000, timeline.gapBeforeUs(1));
        assertEquals("the top layer waits from 4 s to 5 s", 1_000_000, timeline.gapBeforeUs(2));
        assertEquals(0, timeline.gapAfterUs(0));
        assertEquals("the layer beneath waits from 5.5 s to the end",
                2_500_000, timeline.gapAfterUs(1));
    }

    @Test
    public void eachLayerLastsAsLongAsTheOutput() {
        long top = timeline.durationUs(0) + timeline.gapBeforeUs(2) + timeline.durationUs(2)
                + timeline.gapAfterUs(0);
        long beneath = timeline.gapBeforeUs(1) + timeline.durationUs(1) + timeline.gapAfterUs(1);
        assertEquals(timeline.totalUs(), top);
        assertEquals(timeline.totalUs(), beneath);
    }

    @Test
    public void theTopLayerShowsAsMuchAsItsClipsShareOfThePicture() {
        assertEquals(1f, timeline.topOpacityAt(0), EPSILON);
        assertEquals(1f, timeline.topOpacityAt(3_499_999), EPSILON);
        // Clip 0 fades out over clip 1 from 3.5 s to 4 s.
        assertEquals(1f, timeline.topOpacityAt(3_500_000), EPSILON);
        assertEquals(0.5f, timeline.topOpacityAt(3_750_000), EPSILON);
        assertEquals(0.1f, timeline.topOpacityAt(3_950_000), EPSILON);
        // Clip 1 plays alone beneath, with the top layer in its gap.
        assertEquals(0f, timeline.topOpacityAt(4_000_000), EPSILON);
        assertEquals(0f, timeline.topOpacityAt(4_999_999), EPSILON);
        // Clip 2 fades in over clip 1 from 5 s to 5.5 s.
        assertEquals(0f, timeline.topOpacityAt(5_000_000), EPSILON);
        assertEquals(0.25f, timeline.topOpacityAt(5_125_000), EPSILON);
        assertEquals(1f, timeline.topOpacityAt(5_500_000), EPSILON);
        assertEquals(1f, timeline.topOpacityAt(7_999_999), EPSILON);
        assertEquals("the last frame holds", 1f, timeline.topOpacityAt(8_000_000), EPSILON);
    }

    @Test
    public void theLastClipMayBeBeneath() {
        VideoEditTimeline two = VideoEditTimeline.of(new long[] {2_000_000, 2_000_000}, 1_000_000);

        assertEquals(3_000_000, two.totalUs());
        assertEquals(1_000_000, two.gapAfterUs(0));
        assertEquals(0, two.gapAfterUs(1));
        assertEquals(1f, two.topOpacityAt(999_999), EPSILON);
        assertEquals(0.5f, two.topOpacityAt(1_500_000), EPSILON);
        assertEquals(0f, two.topOpacityAt(2_500_000), EPSILON);
        assertEquals(0f, two.topOpacityAt(3_000_000), EPSILON);
    }

    @Test
    public void aCrossfadeIsShortenedToHalfTheShortestClip() {
        VideoEditTimeline shortened =
                VideoEditTimeline.of(new long[] {4_000_000, 600_000, 4_000_000}, 2_000_000);

        assertEquals(300_000, shortened.crossfadeUs());
        assertEquals(3_700_000, shortened.startUs(1));
        assertEquals("the short clip fades in and out without overlapping itself",
                0, shortened.gapBeforeUs(2));
    }

    @Test
    public void theCompositorDrawsTheLayerBeneathOpaqueAndTheTopAsShared() {
        OverlaySettings top = timeline.getOverlaySettings(VideoEditTimeline.TOP, 3_750_000);
        OverlaySettings beneath = timeline.getOverlaySettings(1, 3_750_000);

        assertEquals(0.5f, top.getAlphaScale(), EPSILON);
        assertEquals(1f, beneath.getAlphaScale(), EPSILON);
        assertEquals("nothing but the opacity changes", Pair.create(1f, 1f), top.getScale());
        assertEquals(new Size(1920, 1080), timeline.getOutputSize(
                Arrays.asList(new Size(1920, 1080), new Size(1280, 720))));
    }
}
