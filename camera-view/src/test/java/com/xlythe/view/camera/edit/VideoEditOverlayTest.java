package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
import java.nio.ByteBuffer;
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

    /**
     * A frame at time t is drawn with the item exactly as it stands at t: pixel for pixel the
     * same as the item's pose at t drawn still. The item moves 15 pixels, grows, turns and fades
     * a little every millisecond, so a frame drawn at the millisecond before its own shows.
     */
    @Test
    public void eachFrameIsDrawnAtThePoseOfItsOwnMicrosecond() throws IOException {
        Overlay moving = sticker(Color.RED)
                .setTimeRangeMillis(500, Overlay.UNSET_TIME)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(100, 120).setScale(0.5f)
                                .setRotationDegrees(0).setOpacity(1).build(),
                        new Keyframe.Builder(20).setCenter(400, 200).setScale(1)
                                .setRotationDegrees(60).setOpacity(0.6f).build(),
                        new Keyframe.Builder(40).setCenter(700, 280).setScale(1.5f)
                                .setRotationDegrees(150).setOpacity(0.3f)
                                .setEasing(Keyframe.EASING_IN_OUT).build()))
                .build();
        VideoEditOverlay export = exportOf(800, 400, moving);

        // Keyframe times, 30 fps and 29.97 fps frame times, and the microseconds either side.
        long[] times = {500_000, 500_001, 513_333, 516_667, 519_999, 520_000, 520_001,
                526_693, 533_333, 533_367, 536_700, 539_999, 540_000};
        for (long timeUs : times) {
            Bitmap frame = frameAtMicros(export, timeUs);
            Bitmap expected = frameAtMicros(exportOf(800, 400, moving.atMicros(timeUs)), timeUs);
            assertTrue("the frame at " + timeUs + " µs is the pose at " + timeUs + " µs",
                    frame.sameAs(expected));
            if (timeUs % 1000 >= 300 && timeUs % 1000 <= 700) {
                Bitmap truncated = frameAtMicros(
                        exportOf(800, 400, moving.atMicros(timeUs / 1000 * 1000)), timeUs);
                assertFalse("the millisecond before " + timeUs + " µs is another pose",
                        frame.sameAs(truncated));
            }
        }
    }

    /**
     * At each keyframe's moment of the output (from when the item starts showing), the sticker's
     * middle, measured from the frame's pixels, is the keyframe's, along eased and turned
     * segments and at 30 fps frame times.
     */
    @Test
    public void framesAtKeyframeTimesShowTheKeyframes() throws IOException {
        List<Keyframe> keyframes = Arrays.asList(
                new Keyframe.Builder(0).setCenter(150, 150).build(),
                new Keyframe.Builder(1000).setCenter(650, 250).setRotationDegrees(45)
                        .setEasing(Keyframe.EASING_OUT).build(),
                new Keyframe.Builder(2000).setCenter(400, 100).setRotationDegrees(90)
                        .setEasing(Keyframe.EASING_IN_OUT).build());
        Overlay moving = sticker(Color.BLUE).setTimeRangeMillis(1000, Overlay.UNSET_TIME)
                .setKeyframes(keyframes).build();
        VideoEditOverlay export = exportOf(800, 400, moving);

        for (Keyframe keyframe : keyframes) {
            // A 30 fps frame falls on every whole second, which is where these keyframes are.
            long timeUs = (moving.getStartMillis() + keyframe.getTimeMillis()) * 1000;
            long frameNumber = Math.round(timeUs * 30 / 1_000_000.0);
            assertEquals(timeUs, Math.round(frameNumber * 1_000_000 / 30.0));
            float[] middle = middleOf(frameAtMicros(export, timeUs));
            assertEquals("across at " + keyframe.getTimeMillis() + " ms",
                    keyframe.getCenterX(), middle[0], 0.5f);
            assertEquals("down at " + keyframe.getTimeMillis() + " ms",
                    keyframe.getCenterY(), middle[1], 0.5f);
        }
        // Between keyframes, an eased frame's middle is where the ease puts it at its own time.
        long between = 1_000_000 + Math.round(40 * 1_000_000 / 30.0);
        float[] middle = middleOf(frameAtMicros(export, between));
        Overlay pose = moving.atMicros(between);
        assertEquals(pose.getCenterX(), middle[0], 0.5f);
        assertEquals(pose.getCenterY(), middle[1], 0.5f);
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

    /**
     * What media3 is handed is straight alpha, which its overlay shader blends as
     * overlay × a + video × (1 − a). Read from the bitmap's own memory, which is what is
     * uploaded, and blended that way over blue, half-opaque red comes out halfway between.
     */
    @Test
    public void halfOpaqueItemsBlendHalfwayOverTheVideo() throws IOException {
        VideoEditOverlay overlay = overlayOf(sticker(Color.RED).setCenter(400, 200)
                .setOpacity(0.5f).build());

        Bitmap frame = overlay.getBitmap(0);

        int[] uploaded = uploaded(frame, 40, 20);
        assertEquals("straight red, not premultiplied", 255, uploaded[0], 1);
        assertEquals(128, uploaded[3], 1);
        int[] blended = blendOver(uploaded, Color.BLUE);
        assertEquals("half red", 128, blended[0], 2);
        assertEquals("half the blue beneath", 127, blended[2], 2);
    }

    /** A soft edge, where alpha is between 0 and 1, keeps the sticker's colour undarkened. */
    @Test
    public void softEdgesKeepTheirColour() throws IOException {
        // A sticker of 20 pixels drawn 10 across, so every edge is filtered.
        Bitmap disc = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(
                Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.RED);
        new Canvas(disc).drawCircle(10, 10, 9.3f, paint);
        VideoEditOverlay overlay = overlayOf(sticker(disc).setCenter(400, 200).build());

        Bitmap frame = overlay.getBitmap(0);

        int edges = 0;
        for (int y = 0; y < frame.getHeight(); y++) {
            for (int x = 0; x < frame.getWidth(); x++) {
                int[] uploaded = uploaded(frame, x, y);
                if (uploaded[3] > 50 && uploaded[3] < 235) {
                    edges++;
                    assertTrue("edge at " + x + "," + y + " is " + Arrays.toString(uploaded),
                            uploaded[0] >= 245 && uploaded[1] <= 10 && uploaded[2] <= 10);
                }
            }
        }
        assertTrue("the disc has soft edges: " + edges, edges > 4);
    }

    /** A pixel as the bitmap's memory holds it, which is what the GPU is given: R, G, B, A. */
    private static int[] uploaded(Bitmap bitmap, int x, int y) {
        ByteBuffer buffer = ByteBuffer.allocate(bitmap.getByteCount());
        bitmap.copyPixelsToBuffer(buffer);
        int at = (y * bitmap.getWidth() + x) * 4;
        int[] bytes = {buffer.get(at) & 0xFF, buffer.get(at + 1) & 0xFF,
                buffer.get(at + 2) & 0xFF, buffer.get(at + 3) & 0xFF};
        return redFirst() ? bytes : new int[] {bytes[2], bytes[1], bytes[0], bytes[3]};
    }

    /**
     * Whether ARGB_8888 memory holds red in its first byte. A device keeps it as red, green, blue,
     * alpha, which is what GL uploads; Robolectric's native graphics on a desktop may keep blue
     * first. The order is read from a probe pixel rather than assumed.
     */
    private static boolean redFirst() {
        Bitmap probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        probe.setPixel(0, 0, Color.RED);
        ByteBuffer buffer = ByteBuffer.allocate(4);
        probe.copyPixelsToBuffer(buffer);
        return (buffer.get(0) & 0xFF) == 255;
    }

    /** media3's overlay blend: the overlay's colour by its alpha over the video's. */
    private static int[] blendOver(int[] overlay, int video) {
        float alpha = overlay[3] / 255f;
        return new int[] {
                Math.round(overlay[0] * alpha + Color.red(video) * (1 - alpha)),
                Math.round(overlay[1] * alpha + Color.green(video) * (1 - alpha)),
                Math.round(overlay[2] * alpha + Color.blue(video) * (1 - alpha))};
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
        return exportOf(80, 40, overlays);
    }

    /** The items on an 800x400 canvas over frames of a size. */
    private VideoEditOverlay exportOf(int frameWidth, int frameHeight, Overlay... overlays) {
        List<Overlay> items = Arrays.asList(overlays);
        VideoEditOverlay overlay = new VideoEditOverlay(RuntimeEnvironment.getApplication(),
                items.isEmpty() ? Collections.<Overlay>emptyList() : items, 800, 400);
        overlay.configure(new Size(frameWidth, frameHeight));
        return overlay;
    }

    private static Bitmap frameAt(VideoEditOverlay overlay, long timeMillis) {
        return frameAtMicros(overlay, timeMillis * 1000);
    }

    private static Bitmap frameAtMicros(VideoEditOverlay overlay, long timeUs) {
        // The overlay draws every frame into one bitmap, so each is copied as it comes.
        return overlay.getBitmap(timeUs).copy(Bitmap.Config.ARGB_8888, false);
    }

    /** Where a frame's drawn pixels are centred, weighted by their alpha, in its pixels. */
    private static float[] middleOf(Bitmap frame) {
        double sumX = 0;
        double sumY = 0;
        double total = 0;
        for (int y = 0; y < frame.getHeight(); y++) {
            for (int x = 0; x < frame.getWidth(); x++) {
                int alpha = Color.alpha(frame.getPixel(x, y));
                sumX += (x + 0.5) * alpha;
                sumY += (y + 0.5) * alpha;
                total += alpha;
            }
        }
        assertTrue("something is drawn", total > 0);
        return new float[] {(float) (sumX / total), (float) (sumY / total)};
    }

    private Overlay.Builder sticker(int color) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        return sticker(bitmap);
    }

    private Overlay.Builder sticker(Bitmap bitmap) throws IOException {
        File file = folder.newFile();
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        return Overlay.Builder.image(Uri.fromFile(file), "image/png").setSize(100, 100);
    }
}
