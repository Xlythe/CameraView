package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Items drawn over an export's frames by the moment of each frame. The items are placed on an
 * 800x400 canvas and the frames are 80x40, so a sticker of 100 canvas units covers 10 pixels and
 * a mistake in the stretch between them shows.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
@OptIn(markerClass = UnstableApi.class)
public class VideoEditOverlayTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void aStickerShowsOnlyForItsTimeRange() throws IOException {
        VideoEditOverlay overlay = overlayOf(sticker(Color.RED).setCenter(400, 200)
                .setTimeRangeMillis(1000, 2000).build());

        assertEquals(0, Color.alpha(frameAt(overlay, 500).getPixel(40, 20)));
        assertEquals(Color.RED, frameAt(overlay, 1500).getPixel(40, 20));
        assertEquals("each frame starts clear of the last",
                0, Color.alpha(frameAt(overlay, 2000).getPixel(40, 20)));
    }

    @Test
    public void keyframesMoveAndFadeAStickerThroughTheExport() throws IOException {
        // Shown from 1 s, sliding from a quarter of the way across to three quarters over 1 s
        // while it fades out, on an ease that arrives slowly.
        VideoEditOverlay overlay = overlayOf(sticker(Color.BLUE)
                .setTimeRangeMillis(1000, Overlay.UNSET_TIME)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(200, 200).setOpacity(1).build(),
                        new Keyframe.Builder(1000).setCenter(600, 200).setOpacity(0)
                                .setEasing(Keyframe.EASING_OUT).build()))
                .build());

        Bitmap start = frameAt(overlay, 1000);
        assertEquals(Color.BLUE, start.getPixel(20, 20));
        assertEquals(0, Color.alpha(start.getPixel(60, 20)));

        // Half the time in, ease-out has gone seven eighths of the way: to x = 550, or 55 px,
        // with an eighth of its opacity left.
        Bitmap eased = frameAt(overlay, 1500);
        assertEquals(0, Color.alpha(eased.getPixel(40, 20)));
        assertEquals(32, Color.alpha(eased.getPixel(55, 20)), 2);
    }

    @Test
    public void itemsAreStretchedOverAFrameOfAnySize() throws IOException {
        VideoEditOverlay overlay = overlayOf(sticker(Color.GREEN).setCenter(700, 100).build());
        overlay.configure(new Size(160, 80));

        Bitmap frame = overlay.getBitmap(0);
        assertEquals(160, frame.getWidth());
        assertEquals(80, frame.getHeight());
        assertEquals(Color.GREEN, frame.getPixel(140, 20));
        assertEquals(0, Color.alpha(frame.getPixel(140, 60)));
    }

    @Test
    public void textIsDrawnAndAStickerThatWillNotDecodeIsLeftOut() throws IOException {
        File junk = folder.newFile("junk.png");
        try (OutputStream out = new FileOutputStream(junk)) {
            out.write(new byte[] {1, 2, 3});
        }
        Overlay broken = Overlay.Builder.image(Uri.fromFile(junk), "image/png")
                .setCenter(400, 200).setSize(100, 100).build();
        Overlay caption = Overlay.Builder.text("caption").setCenter(400, 300).setSize(400, 80)
                .setBackground(Overlay.BACKGROUND_SOLID, Color.YELLOW).build();
        VideoEditOverlay overlay = overlayOf(broken, caption);

        Bitmap frame = frameAt(overlay, 0);
        assertEquals("nothing where the broken sticker was",
                0, Color.alpha(frame.getPixel(40, 20)));
        int covered = 0;
        for (int x = 20; x < 60; x++) {
            if (Color.alpha(frame.getPixel(x, 30)) > 0) {
                covered++;
            }
        }
        assertTrue("the caption's block is drawn, " + covered, covered > 20);
    }

    private VideoEditOverlay overlayOf(Overlay... overlays) {
        List<Overlay> items = Arrays.asList(overlays);
        VideoEditOverlay overlay = new VideoEditOverlay(RuntimeEnvironment.getApplication(),
                items.isEmpty() ? Collections.<Overlay>emptyList() : items, 800, 400);
        overlay.configure(new Size(80, 40));
        return overlay;
    }

    private static Bitmap frameAt(VideoEditOverlay overlay, long timeMillis) {
        // The overlay draws every frame into one bitmap, so each is copied as it comes.
        return overlay.getBitmap(timeMillis * 1000).copy(Bitmap.Config.ARGB_8888, false);
    }

    private Overlay.Builder sticker(int color) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        File file = folder.newFile();
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        return Overlay.Builder.image(Uri.fromFile(file), "image/png").setSize(100, 100);
    }
}
