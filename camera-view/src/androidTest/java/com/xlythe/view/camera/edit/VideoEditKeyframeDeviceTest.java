package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Items moving by keyframes through a real export on a device: a sticker and a line of text over
 * a recording, written by {@link VideoEditor} through the device's own decoder, GL pipeline and
 * encoder, then decoded frame by frame. Every frame is measured against where its items stand at
 * that frame's own presentation time: the sticker's middle, size, turn and opacity, and the
 * text's middle.
 *
 * <p>The recording is grey with a white bar along its bottom that steps 4 pixels right each
 * frame, so the bar says which frame of the recording each output frame came from. That lets the
 * trimmed, sped-up export show both clocks at once: the picture from the recording's, and the
 * items from the output's, which starts at 0. A second copy of the recording says to turn it a
 * quarter, as a phone held upright records, and its items are placed on the upright picture.</p>
 *
 * <p>The asset recordings are AV1. H.264 and HEVC recordings like them are written on the device
 * by its own encoder, {@link VideoEditSyntheticRecording}, so they are what a phone records and
 * hold nothing filmed. A test skips a recording whose type the device's first decoder cannot
 * decode in an app's own process, and says why: the API 37 emulator's goldfish H.264 decoder
 * fails its first buffer there ("Failed to send buffer with BufferPool", then
 * "queueCSDInputBuffer failed w/ error 14"), though it plays in the media server, and API 28 has
 * no AV1 decoder. The exports are read back with the platform's software decoders.</p>
 *
 * <p>The exports and a table of every frame's measurements are kept in the app's external files,
 * under {@code keyframes}.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 23)
public final class VideoEditKeyframeDeviceTest {
    private static final String TAG = "VideoEditKeyframes";

    /** The recording as it is stored: its size in pixels and its frame rate. */
    private static final int CODED_WIDTH = 640;
    private static final int CODED_HEIGHT = 360;
    private static final int FPS = 30;
    /** How far right the bar steps each frame of the recording. */
    private static final int BAR_STEP = 4;
    /** Where the bar runs, in rows of the recording as stored. */
    private static final int BAR_TOP = 344;
    private static final int BAR_BOTTOM = 356;
    /** The sticker's size at a scale of 1: a 2:1 rectangle, so its turn can be measured. */
    private static final int STICKER_WIDTH = 96;
    private static final int STICKER_HEIGHT = 48;
    /** The GIF sticker's size: its 8x4 pixels drawn 20 times over. */
    private static final int GIF_WIDTH = 160;
    private static final int GIF_HEIGHT = 80;
    /** When the GIF's first frame, red on its left half, gives way to blue on its right, in ms. */
    private static final long GIF_FIRST_FRAME_MS = 100;
    /** How long the GIF takes to come round again, in milliseconds. */
    private static final long GIF_CYCLE_MS = 400;

    /** The most a measured middle may stray from where the item stands, in pixels. */
    private static final float POSITION_TOLERANCE = 2.5f;
    /** The most a measured turn may stray, in degrees. */
    private static final float TURN_TOLERANCE = 3f;
    /** The most a measured opacity may stray. */
    private static final float OPACITY_TOLERANCE = 0.12f;
    /** The most a measured area may stray, as a share of what it should be. */
    private static final float AREA_TOLERANCE = 0.12f;
    /** How long an export may take on a slow emulator. */
    private static final long EXPORT_TIMEOUT_SECONDS = 300;

    /** Magenta's chroma, as an encoder writes it: Cb and Cr away from grey's 128. */
    private static final float MAGENTA_U = 84f;
    private static final float MAGENTA_V = 100f;
    /** Green's chroma, the other way from grey. */
    private static final float GREEN_U = -84f;
    private static final float GREEN_V = -100f;
    /** Pure red's Cr and pure blue's Cb, away from grey. */
    private static final float RED_V = 112f;
    private static final float BLUE_U = 112f;
    /** Chroma weaker than this share of an item's colour is taken as the grey beneath. */
    private static final float WEIGHT_FLOOR = 0.1f;

    /** The test's context, whose files hold the recording, the stickers and the exports. */
    private Context mContext;
    /** Where the exports and measurements are kept, to pull from the device. */
    private File mKept;

    @Before
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        mKept = new File(mContext.getExternalFilesDir(null), "keyframes");
        assertTrue(mKept.isDirectory() || mKept.mkdirs());
    }

    /**
     * The sticker moves along four keyframes, linear, ease-out and ease-in-out, growing, turning
     * twice round and fading to half and back; the text slides and turns from half a second in.
     * Every frame of the export puts both where they stand at its own time.
     */
    @Test
    public void everyFrameShowsTheItemsWhereTheirKeyframesPutThem() throws Exception {
        assumeDecodable(asset("plain.mp4"));
        List<Overlay> items = items(CODED_WIDTH, CODED_HEIGHT);
        File output = export("plain.mp4", new VideoEdits.Builder()
                .setOverlays(items, CODED_WIDTH, CODED_HEIGHT).build(), "moving.mp4");

        List<Frame> frames = decode(output);
        assertEquals("every frame of the recording is kept", 4 * FPS, frames.size());
        check(frames, items, /* sourceStartUs= */ 0, /* speed= */ 1f, "moving.tsv");

        // A frame falls on each keyframe of the sticker, and shows it.
        Overlay sticker = items.get(0);
        for (Keyframe keyframe : sticker.getKeyframes()) {
            long timeUs = (sticker.getStartMillis() + keyframe.getTimeMillis()) * 1000;
            Frame frame = nearest(frames, timeUs);
            assertTrue("a frame at " + timeUs + " µs, not " + frame.timeUs,
                    Math.abs(frame.timeUs - timeUs) <= 1000);
            assertEquals(keyframe.getCenterX(), frame.magenta.x, POSITION_TOLERANCE);
            assertEquals(keyframe.getCenterY(), frame.magenta.y, POSITION_TOLERANCE);
        }
    }

    /**
     * Trimmed to its last 3 s and played at twice the speed: the picture comes from 1 s into the
     * recording onwards, two of its frames a frame, while the items are timed by the output,
     * whose first frame is at 0.
     */
    @Test
    public void aTrimmedSpedUpExportTimesTheItemsByTheOutput() throws Exception {
        assumeDecodable(asset("plain.mp4"));
        List<Overlay> items = items(CODED_WIDTH, CODED_HEIGHT);
        File output = export("plain.mp4", new VideoEdits.Builder()
                .setTimeRangeMs(1000, 4000)
                .setSpeed(2f)
                .setOverlays(items, CODED_WIDTH, CODED_HEIGHT).build(), "trimmed-2x.mp4");

        List<Frame> frames = decode(output);
        assertTrue("about 1.5 s of output, " + frames.size() + " frames",
                frames.size() >= 40 && frames.size() <= 95);
        assertEquals("the output starts at 0", 0, frames.get(0).timeUs, 1000);
        check(frames, items, /* sourceStartUs= */ 1_000_000, /* speed= */ 2f, "trimmed-2x.tsv");
    }

    /**
     * A recording that says to turn it a quarter, as a phone held upright records, shows 360
     * wide and 640 tall. Its items are placed on that upright picture, as an OverlayView over its
     * player places them, and stay there in the export however the export is stored.
     */
    @Test
    public void aTurnedRecordingKeepsItsItemsOnTheUprightPicture() throws Exception {
        assumeDecodable(asset("turned.mp4"));
        List<Overlay> items = items(CODED_HEIGHT, CODED_WIDTH);
        File output = export("turned.mp4", new VideoEdits.Builder()
                .setOverlays(items, CODED_HEIGHT, CODED_WIDTH).build(), "turned.mp4");

        List<Frame> frames = decode(output);
        assertEquals(4 * FPS, frames.size());
        assertEquals("upright, 360 wide and 640 tall", CODED_HEIGHT + "x" + CODED_WIDTH,
                frames.get(0).displayWidth + "x" + frames.get(0).displayHeight);
        check(frames, items, /* sourceStartUs= */ -1, /* speed= */ 1f, "turned.tsv");
    }

    /** An H.264 recording from the device's own encoder, as a phone records. */
    @Test
    public void anH264RecordingFrameByFrame() throws Exception {
        checkRecorded(MediaFormat.MIMETYPE_VIDEO_AVC, 0, "h264");
    }

    /** An HEVC recording from the device's own encoder. */
    @Test
    public void anHevcRecordingFrameByFrame() throws Exception {
        checkRecorded(MediaFormat.MIMETYPE_VIDEO_HEVC, 0, "hevc");
    }

    /** An H.264 recording held upright, which says to turn it a quarter, as a phone's does. */
    @Test
    public void aPortraitH264RecordingFrameByFrame() throws Exception {
        checkRecorded(MediaFormat.MIMETYPE_VIDEO_AVC, 90, "h264-portrait");
    }

    /** An HEVC recording held upright. */
    @Test
    public void aPortraitHevcRecordingFrameByFrame() throws Exception {
        checkRecorded(MediaFormat.MIMETYPE_VIDEO_HEVC, 90, "hevc-portrait");
    }

    /**
     * A GIF sticker keeps its own animation running through the export, timed from when it
     * starts showing, while its keyframes move and grow it: each frame shows the GIF's first
     * frame (red, on its left half) or its second (blue, on its right) as the clock says, each
     * half where the item stands.
     */
    @Test
    public void aGifStickerAnimatesThroughTheExport() throws Exception {
        File recording = anyDecodableRecording();
        Overlay gif = Overlay.Builder.image(gifUri(), "image/gif")
                .setSize(GIF_WIDTH, GIF_HEIGHT)
                .setTimeRangeMillis(500, Overlay.UNSET_TIME)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(160, 160).setScale(1).build(),
                        new Keyframe.Builder(2000).setCenter(480, 200).setScale(1.5f)
                                .build()))
                .build();
        File output = export(recording, new VideoEdits.Builder()
                .setOverlays(Collections.singletonList(gif), CODED_WIDTH, CODED_HEIGHT)
                .build(), "gif-" + recording.getName());

        List<Frame> frames = decode(output);
        assertTrue(frames.size() >= 4 * FPS - 2);
        int seenFirst = 0;
        int seenSecond = 0;
        try (Writer writer = new FileWriter(new File(mKept, "gif.tsv"))) {
            writer.write("timeUs\tgifFrame\tred\tblue\tshownX\tshownY\texpectedX\texpectedY\n");
            for (Frame frame : frames) {
                boolean shown = gif.isShownAtMicros(frame.timeUs);
                long sinceStartMs = (frame.timeUs - gif.getStartMillis() * 1000) / 1000;
                boolean first = sinceStartMs % GIF_CYCLE_MS < GIF_FIRST_FRAME_MS;
                Overlay pose = gif.atMicros(frame.timeUs);
                float half = GIF_WIDTH * pose.getScale() / 4;
                Shape lit = first ? frame.red : frame.blue;
                writer.write(String.format(Locale.US,
                        "%d\t%s\t%.0f\t%.0f\t%.2f\t%.2f\t%.2f\t%.2f\n",
                        frame.timeUs, !shown ? "-" : first ? "red" : "blue", frame.red.area,
                        frame.blue.area, lit.x, lit.y,
                        pose.getCenterX() + (first ? -half : half), pose.getCenterY()));
            }
        }
        for (Frame frame : frames) {
            String at = " at " + frame.timeUs + " µs";
            if (!gif.isShownAtMicros(frame.timeUs)) {
                assertTrue("no sticker yet" + at, frame.red.area + frame.blue.area < 40);
                continue;
            }
            long sinceStartMs = (frame.timeUs - gif.getStartMillis() * 1000) / 1000;
            boolean first = sinceStartMs % GIF_CYCLE_MS < GIF_FIRST_FRAME_MS;
            Overlay pose = gif.atMicros(frame.timeUs);
            float halfArea = GIF_WIDTH * GIF_HEIGHT / 2f * pose.getScale() * pose.getScale();
            Shape lit = first ? frame.red : frame.blue;
            Shape dark = first ? frame.blue : frame.red;
            assertEquals((first ? "the red frame" : "the blue frame") + at,
                    halfArea, lit.area, halfArea * AREA_TOLERANCE);
            assertTrue("not the other frame" + at + ", " + dark.area,
                    dark.area < halfArea * 0.05f);
            float half = GIF_WIDTH * pose.getScale() / 4;
            assertEquals("its half across" + at,
                    pose.getCenterX() + (first ? -half : half), lit.x, POSITION_TOLERANCE);
            assertEquals("its half down" + at, pose.getCenterY(), lit.y, POSITION_TOLERANCE);
            if (first) {
                seenFirst++;
            } else {
                seenSecond++;
            }
        }
        assertTrue("both frames show, " + seenFirst + " and " + seenSecond,
                seenFirst > 5 && seenSecond > 20);
    }

    /**
     * Writes a recording with the device's own encoder, then exports it with the moving sticker
     * and text and checks every frame. Skipped where the device has no such encoder, or where
     * its first decoder for the type cannot decode in this process.
     */
    private void checkRecorded(@NonNull String mime, int rotation, @NonNull String name)
            throws Exception {
        File recording = new File(mContext.getCacheDir(), "keyframe-" + name + ".mp4");
        assumeTrue("no " + mime + " encoder", VideoEditSyntheticRecording.write(recording, mime,
                CODED_WIDTH, CODED_HEIGHT, FPS, 4 * FPS, rotation));
        assumeDecodable(recording);
        boolean upright = rotation % 180 == 0;
        int width = upright ? CODED_WIDTH : CODED_HEIGHT;
        int height = upright ? CODED_HEIGHT : CODED_WIDTH;
        List<Overlay> items = items(width, height);
        File output = export(recording, new VideoEdits.Builder()
                .setOverlays(items, width, height).build(), name + ".mp4");

        List<Frame> frames = decode(output);
        assertEquals("every frame of the recording is kept", 4 * FPS, frames.size());
        assertEquals(width + "x" + height,
                frames.get(0).displayWidth + "x" + frames.get(0).displayHeight);
        check(frames, items, /* sourceStartUs= */ upright ? 0 : -1, /* speed= */ 1f,
                name + ".tsv");
    }

    /** Skips the test, saying why, if the device's first decoder cannot decode a recording. */
    private static void assumeDecodable(@NonNull File recording) throws IOException {
        String why = VideoEditSyntheticRecording.whyNotDecodable(recording);
        if (why != null) {
            Log.i(TAG, "Skipped: " + why);
        }
        assumeTrue(why, why == null);
    }

    /**
     * A recording the device decodes: the AV1 asset, or else one written by its own H.264 or
     * HEVC encoder.
     */
    @NonNull
    private File anyDecodableRecording() throws IOException {
        File av1 = asset("plain.mp4");
        if (VideoEditSyntheticRecording.whyNotDecodable(av1) == null) {
            return av1;
        }
        for (String mime : new String[] {MediaFormat.MIMETYPE_VIDEO_AVC,
                MediaFormat.MIMETYPE_VIDEO_HEVC}) {
            File recorded = new File(mContext.getCacheDir(), "keyframe-any.mp4");
            if (VideoEditSyntheticRecording.write(recorded, mime, CODED_WIDTH, CODED_HEIGHT, FPS,
                    4 * FPS, 0) && VideoEditSyntheticRecording.whyNotDecodable(recorded) == null) {
                return recorded;
            }
        }
        assumeTrue("no recording this device decodes", false);
        throw new AssertionError();
    }

    /** One of the recordings in the test assets, copied to a file. */
    @NonNull
    private File asset(@NonNull String recording) throws IOException {
        File input = new File(mContext.getCacheDir(), "keyframe-" + recording);
        try (InputStream in = mContext.getAssets().open("keyframes/" + recording);
                OutputStream out = new FileOutputStream(input)) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        return input;
    }

    /** The two-frame GIF the unit tests use, copied to a file. */
    @NonNull
    private Uri gifUri() throws IOException {
        File file = new File(mContext.getCacheDir(), "keyframe-two-frames.gif");
        try (InputStream in = mContext.getAssets().open("editor/two_frames.gif");
                OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        return Uri.fromFile(file);
    }

    /**
     * Checks each frame: the bar against the recording's clock, unless the source start is
     * negative, and the items against the output's. Writes every measurement to a table first,
     * so a failure can be read whole.
     */
    private void check(@NonNull List<Frame> frames, @NonNull List<Overlay> items,
            long sourceStartUs, float speed, @NonNull String table) throws IOException {
        Overlay sticker = items.get(0);
        Overlay text = items.get(1);
        float strength = fullStrength(frames, sticker);
        Log.i(TAG, table + ": the sticker's colour comes out at " + strength + " of BT.709's");
        try (Writer writer = new FileWriter(new File(mKept, table))) {
            writer.write("# the sticker's full colour is " + strength + " of BT.709's\n");
            writer.write("timeUs\tbarX\texpectedBarX\tstickerX\tstickerY\texpectedX\texpectedY"
                    + "\tturn\texpectedTurn\topacity\texpectedOpacity\tarea\texpectedArea"
                    + "\ttextX\ttextY\texpectedTextX\texpectedTextY\n");
            for (Frame frame : frames) {
                Overlay pose = sticker.atMicros(frame.timeUs);
                Overlay words = text.atMicros(frame.timeUs);
                writer.write(String.format(Locale.US, "%d\t%.1f\t%.1f\t%.2f\t%.2f\t%.2f\t%.2f"
                                + "\t%.1f\t%.1f\t%.3f\t%.3f\t%.0f\t%.0f\t%.2f\t%.2f\t%.2f\t%.2f\n",
                        frame.timeUs, frame.barX, expectedBarX(frame.timeUs, sourceStartUs, speed),
                        frame.magenta.x, frame.magenta.y, pose.getCenterX(), pose.getCenterY(),
                        frame.magenta.turn, pose.getRotationDegrees(),
                        frame.opacityAt(pose) / strength, pose.getOpacity(),
                        frame.magenta.area / strength, expectedArea(pose), frame.green.x,
                        frame.green.y,
                        text.isShownAtMicros(frame.timeUs) ? words.getCenterX() : -1,
                        text.isShownAtMicros(frame.timeUs) ? words.getCenterY() : -1));
            }
        }
        for (Frame frame : frames) {
            String at = " at " + frame.timeUs + " µs";
            if (sourceStartUs >= 0) {
                assertEquals("the picture is the recording's frame" + at,
                        expectedBarX(frame.timeUs, sourceStartUs, speed), frame.barX, 3f);
            }

            Overlay pose = sticker.atMicros(frame.timeUs);
            assertEquals("the sticker's middle across" + at,
                    pose.getCenterX(), frame.magenta.x, POSITION_TOLERANCE);
            assertEquals("the sticker's middle down" + at,
                    pose.getCenterY(), frame.magenta.y, POSITION_TOLERANCE);
            assertEquals("the sticker's turn" + at, 0f,
                    halfTurnDifference(frame.magenta.turn, pose.getRotationDegrees()),
                    TURN_TOLERANCE);
            assertEquals("the sticker's opacity" + at,
                    pose.getOpacity(), frame.opacityAt(pose) / strength, OPACITY_TOLERANCE);
            float area = expectedArea(pose);
            assertEquals("the sticker's size" + at, area, frame.magenta.area / strength,
                    area * AREA_TOLERANCE);

            if (text.isShownAtMicros(frame.timeUs)) {
                Overlay words = text.atMicros(frame.timeUs);
                assertEquals("the text's middle across" + at,
                        words.getCenterX(), frame.green.x, POSITION_TOLERANCE);
                assertEquals("the text's middle down" + at,
                        words.getCenterY(), frame.green.y, POSITION_TOLERANCE);
            } else {
                assertTrue("no text" + at + ", " + frame.green.weight,
                        frame.green.weight < 20);
            }
        }
    }

    /**
     * How strong the sticker's magenta comes out where it is fully opaque, against magenta's
     * chroma under BT.709: the median over the frames where it stands at full opacity. Encoders
     * write different colour matrices (under BT.601 magenta's chroma is about 0.88 of BT.709's)
     * and do not always say which, so opacity and size are read against this. It is checked to
     * be near 1, so a sticker drawn faded throughout still fails.
     */
    private static float fullStrength(@NonNull List<Frame> frames, @NonNull Overlay sticker) {
        List<Float> strengths = new ArrayList<>();
        for (Frame frame : frames) {
            Overlay pose = sticker.atMicros(frame.timeUs);
            if (pose.getOpacity() >= 0.999f) {
                strengths.add(frame.opacityAt(pose));
            }
        }
        assertTrue("frames with the sticker fully opaque", !strengths.isEmpty());
        Collections.sort(strengths);
        float strength = strengths.get(strengths.size() / 2);
        assertTrue("magenta comes out as magenta, at " + strength + " of BT.709's",
                strength > 0.8f && strength < 1.1f);
        return strength;
    }

    /**
     * The sticker, in the top half, and the text, in the bottom half, so neither covers the
     * other or the bar, on an upright picture of a size.
     */
    @NonNull
    private List<Overlay> items(int width, int height) throws IOException {
        Overlay sticker = Overlay.Builder.image(stickerUri(), "image/png")
                .setSize(STICKER_WIDTH, STICKER_HEIGHT)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(0.16f * width, 0.25f * height)
                                .setScale(1).setRotationDegrees(0).setOpacity(1).build(),
                        new Keyframe.Builder(1000).setCenter(0.84f * width, 0.25f * height)
                                .setScale(1.5f).setRotationDegrees(90).build(),
                        new Keyframe.Builder(2000).setCenter(0.84f * width, 0.36f * height)
                                .setScale(1).setRotationDegrees(180).setOpacity(0.5f)
                                .setEasing(Keyframe.EASING_OUT).build(),
                        new Keyframe.Builder(3000).setCenter(0.16f * width, 0.3f * height)
                                .setRotationDegrees(360).setOpacity(1)
                                .setEasing(Keyframe.EASING_IN_OUT).build()))
                .build();
        // Green text on a green block, so it reads as one solid shape to measure.
        OverlayContent laidOut = OverlayContent.text("MOVE", Color.GREEN, 32);
        Overlay text = Overlay.Builder.text("MOVE")
                .setTextColor(Color.GREEN)
                .setBackground(Overlay.BACKGROUND_SOLID, Color.GREEN)
                .setSize(laidOut.width(), laidOut.height())
                .setTimeRangeMillis(500, 3500)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(0.25f * width, 0.75f * height)
                                .setRotationDegrees(0).build(),
                        new Keyframe.Builder(1500).setCenter(0.75f * width, 0.75f * height)
                                .setRotationDegrees(20).build(),
                        new Keyframe.Builder(2500).setCenter(0.5f * width, 0.69f * height)
                                .setRotationDegrees(-10)
                                .setEasing(Keyframe.EASING_IN_OUT).build()))
                .build();
        return Arrays.asList(sticker, text);
    }

    /** A solid magenta sticker, written as a PNG. */
    @NonNull
    private Uri stickerUri() throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(STICKER_WIDTH, STICKER_HEIGHT,
                Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.MAGENTA);
        File file = new File(mContext.getCacheDir(), "keyframe-sticker.png");
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        return Uri.fromFile(file);
    }

    /** Exports one of the asset recordings with edits, keeping the result under a name. */
    @NonNull
    private File export(@NonNull String recording, @NonNull VideoEdits edits,
            @NonNull String name) throws Exception {
        return export(asset(recording), edits, name);
    }

    /** Exports a recording with edits, keeping the result under a name. */
    @NonNull
    private File export(@NonNull File input, @NonNull VideoEdits edits, @NonNull String name)
            throws Exception {
        File output = new File(mKept, name);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<File> result = new AtomicReference<>();
        long start = System.currentTimeMillis();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            VideoEditor editor = new VideoEditor(mContext, input, output, edits);
            editor.setOnVideoEditedListener(new VideoEditor.OnVideoEditedListener() {
                @Override
                public void onVideoEdited(File file) {
                    result.set(file);
                    done.countDown();
                }

                @Override
                public void onFailure() {
                    done.countDown();
                }
            });
            editor.start();
        });
        assertTrue("the export finishes", done.await(EXPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull("the export succeeds", result.get());
        Log.i(TAG, name + " took " + (System.currentTimeMillis() - start) + " ms, "
                + output.length() + " bytes");
        return output;
    }

    /**
     * Where the bar is in the output frame at a time, from the recording frame it shows. The
     * recording's first frame has its bar one step in, from 4 to 8 pixels across.
     */
    private static float expectedBarX(long timeUs, long sourceStartUs, float speed) {
        double sourceUs = sourceStartUs + timeUs * (double) speed;
        long frame = Math.round(sourceUs * FPS / 1_000_000.0);
        return (frame + 1) * BAR_STEP + BAR_STEP / 2f;
    }

    /**
     * How many pixels a sticker at a pose covers, counted at full strength: a sticker at half
     * opacity counts half.
     */
    private static float expectedArea(@NonNull Overlay pose) {
        return STICKER_WIDTH * STICKER_HEIGHT * pose.getScale() * pose.getScale()
                * pose.getOpacity();
    }

    /** How far apart two turns of a 2:1 rectangle look, which repeats every half turn. */
    private static float halfTurnDifference(float measured, float expected) {
        float difference = (measured - expected) % 180f;
        if (difference > 90f) {
            difference -= 180f;
        } else if (difference < -90f) {
            difference += 180f;
        }
        return difference;
    }

    @NonNull
    private static Frame nearest(@NonNull List<Frame> frames, long timeUs) {
        Frame nearest = frames.get(0);
        for (Frame frame : frames) {
            if (Math.abs(frame.timeUs - timeUs) < Math.abs(nearest.timeUs - timeUs)) {
                nearest = frame;
            }
        }
        return nearest;
    }

    /** Decodes every frame of a video, measuring each, upright, as it comes. */
    @NonNull
    private static List<Frame> decode(@NonNull File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(file.getPath());
        MediaFormat format = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                extractor.selectTrack(i);
                format = extractor.getTrackFormat(i);
                break;
            }
        }
        assertNotNull("a video track in " + file, format);
        int rotation = format.containsKey(MediaFormat.KEY_ROTATION)
                ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
        Log.i(TAG, file.getName() + ": " + format);
        MediaCodec codec = MediaCodec.createByCodecName(
                softwareDecoder(format.getString(MediaFormat.KEY_MIME)));
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        codec.configure(format, null, null, 0);
        codec.start();
        List<Frame> frames = new ArrayList<>();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        try {
            while (true) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 10_000);
                if (out < 0) {
                    continue;
                }
                if (info.size > 0) {
                    Image image = codec.getOutputImage(out);
                    assertNotNull(image);
                    frames.add(new Frame(info.presentationTimeUs, image, rotation));
                    image.close();
                }
                codec.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        } finally {
            codec.stop();
            codec.release();
            extractor.release();
        }
        return frames;
    }

    /** The platform's own software decoder for a type, which every device has. */
    @NonNull
    private static String softwareDecoder(@NonNull String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .getCodecInfos()) {
            if (info.isEncoder() || !(info.getName().startsWith("c2.android.")
                    || info.getName().startsWith("OMX.google."))) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mime)) {
                    return info.getName();
                }
            }
        }
        throw new AssertionError("No software decoder for " + mime);
    }

    /** What one decoded frame shows, measured on the picture as it shows upright. */
    private static final class Frame {
        /** When the frame shows, in microseconds from the output's start. */
        final long timeUs;
        /** The picture's size as it shows upright. */
        final int displayWidth;
        final int displayHeight;
        /** The middle of the bar along the bottom, in pixels across, or -1 if not measured. */
        final float barX;
        /** The sticker, found by its magenta. */
        final Shape magenta;
        /** The text, found by its green. */
        final Shape green;
        /** The GIF's first frame, found by its red, and its second, by its blue. */
        final Shape red;
        final Shape blue;
        /** Each stored chroma sample's share of magenta, from 0 to 1, a row at a time. */
        final float[] magentaWeights;
        /** How many chroma samples there are across and down, as stored. */
        final int chromaWidth;
        final int chromaHeight;
        /** How far the stored picture turns clockwise to show upright, in degrees. */
        final int rotation;

        Frame(long timeUs, @NonNull Image image, int rotation) {
            this.timeUs = timeUs;
            this.rotation = rotation;
            Rect crop = image.getCropRect();
            int width = crop.width();
            int height = crop.height();
            boolean sideways = rotation % 180 != 0;
            displayWidth = sideways ? height : width;
            displayHeight = sideways ? width : height;
            Image.Plane luma = image.getPlanes()[0];
            Image.Plane cb = image.getPlanes()[1];
            Image.Plane cr = image.getPlanes()[2];

            if (rotation == 0 && width == CODED_WIDTH && height == CODED_HEIGHT) {
                double barSum = 0;
                int barCount = 0;
                for (int y = BAR_TOP; y < BAR_BOTTOM; y++) {
                    for (int x = 0; x < width; x++) {
                        if (sample(luma, crop.left + x, crop.top + y) > 200) {
                            barSum += x + 0.5;
                            barCount++;
                        }
                    }
                }
                barX = barCount == 0 ? -1 : (float) (barSum / barCount);
            } else {
                barX = -1;
            }

            chromaWidth = width / 2;
            chromaHeight = height / 2;
            magentaWeights = new float[chromaWidth * chromaHeight];
            float[] greenWeights = new float[chromaWidth * chromaHeight];
            float[] redWeights = new float[chromaWidth * chromaHeight];
            float[] blueWeights = new float[chromaWidth * chromaHeight];
            for (int y = 0; y < chromaHeight; y++) {
                for (int x = 0; x < chromaWidth; x++) {
                    float u = sample(cb, crop.left / 2 + x, crop.top / 2 + y) - 128f;
                    float v = sample(cr, crop.left / 2 + x, crop.top / 2 + y) - 128f;
                    int at = y * chromaWidth + x;
                    magentaWeights[at] = clamp(Math.min(u / MAGENTA_U, v / MAGENTA_V));
                    greenWeights[at] = clamp(Math.min(u / GREEN_U, v / GREEN_V));
                    // Red is the one colour here with Cr up and Cb down, and blue the reverse.
                    redWeights[at] = u < 0 ? clamp(v / RED_V) : 0f;
                    blueWeights[at] = v < 0 ? clamp(u / BLUE_U) : 0f;
                }
            }
            magenta = new Shape(magentaWeights, chromaWidth, chromaHeight, rotation);
            green = new Shape(greenWeights, chromaWidth, chromaHeight, rotation);
            this.red = new Shape(redWeights, chromaWidth, chromaHeight, rotation);
            this.blue = new Shape(blueWeights, chromaWidth, chromaHeight, rotation);
        }

        /** How opaque the sticker looks in the middle of where it stands. */
        float opacityAt(@NonNull Overlay pose) {
            float[] stored = stored(pose.getCenterX(), pose.getCenterY(), rotation,
                    chromaWidth * 2, chromaHeight * 2);
            int centerX = (int) (stored[0] / 2);
            int centerY = (int) (stored[1] / 2);
            float sum = 0;
            int count = 0;
            for (int y = centerY - 3; y <= centerY + 3; y++) {
                for (int x = centerX - 3; x <= centerX + 3; x++) {
                    if (x >= 0 && y >= 0 && x < chromaWidth && y < chromaHeight) {
                        sum += magentaWeights[y * chromaWidth + x];
                        count++;
                    }
                }
            }
            return count == 0 ? 0 : sum / count;
        }

        private static float clamp(float weight) {
            return weight < WEIGHT_FLOOR ? 0f : Math.min(1f, weight);
        }

        private static int sample(@NonNull Image.Plane plane, int x, int y) {
            return plane.getBuffer().get(y * plane.getRowStride() + x * plane.getPixelStride())
                    & 0xFF;
        }
    }

    /**
     * Where a point of the stored picture shows once turned upright, for a stored picture of a
     * size turned clockwise by a rotation.
     */
    @NonNull
    private static float[] upright(float x, float y, int rotation, int width, int height) {
        switch (rotation) {
            case 90:
                return new float[] {height - y, x};
            case 180:
                return new float[] {width - x, height - y};
            case 270:
                return new float[] {y, width - x};
            default:
                return new float[] {x, y};
        }
    }

    /** Where a point of the upright picture is stored, the other way from {@link #upright}. */
    @NonNull
    private static float[] stored(float x, float y, int rotation, int width, int height) {
        switch (rotation) {
            case 90:
                return new float[] {y, height - x};
            case 180:
                return new float[] {width - x, height - y};
            case 270:
                return new float[] {width - y, x};
            default:
                return new float[] {x, y};
        }
    }

    /**
     * A shape found by its colour's weight in each chroma sample: its middle and area in the
     * upright picture's pixels, and the way its long side points, in degrees clockwise.
     */
    private static final class Shape {
        /** The summed weight, in chroma samples. */
        final float weight;
        /** The middle, in pixels of the upright picture. */
        final float x;
        final float y;
        /** The area at full strength, in pixels. */
        final float area;
        /** Which way the long side points, in degrees clockwise from across, upright. */
        final float turn;

        Shape(@NonNull float[] weights, int width, int height, int rotation) {
            double sum = 0;
            double sumX = 0;
            double sumY = 0;
            for (int row = 0; row < height; row++) {
                for (int column = 0; column < width; column++) {
                    float w = weights[row * width + column];
                    sum += w;
                    sumX += w * (column + 0.5);
                    sumY += w * (row + 0.5);
                }
            }
            double meanX = sum == 0 ? 0 : sumX / sum;
            double meanY = sum == 0 ? 0 : sumY / sum;
            double xx = 0;
            double yy = 0;
            double xy = 0;
            for (int row = 0; row < height; row++) {
                for (int column = 0; column < width; column++) {
                    float w = weights[row * width + column];
                    double dx = column + 0.5 - meanX;
                    double dy = row + 0.5 - meanY;
                    xx += w * dx * dx;
                    yy += w * dy * dy;
                    xy += w * dx * dy;
                }
            }
            weight = (float) sum;
            // Each chroma sample covers 2x2 pixels of the picture.
            float[] middle = upright((float) (meanX * 2), (float) (meanY * 2), rotation,
                    width * 2, height * 2);
            x = middle[0];
            y = middle[1];
            area = (float) (sum * 4);
            turn = (float) Math.toDegrees(0.5 * Math.atan2(2 * xy, xx - yy)) + rotation;
        }
    }
}
