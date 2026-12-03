package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;
import android.hardware.Camera;
import android.util.Size;
import android.util.SizeF;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What a recording says about the camera that recorded it, for steadying it: the camera and the
 * 35 mm equivalent focal length every recording now writes, read back through MediaTags, and
 * the motion, frames and lens the video editor reads.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class RecordedMotionTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    // ---------- The lens ----------

    @Test
    public void aFramesFocalLengthIsMeasuredOnTheSensorAreaItShows() {
        // A 5 mm lens over a 6.4 by 4.8 mm sensor, whose 4:3 diagonal is 8 mm.
        LensGeometry lens = new LensGeometry(5, 6.4, 4.8, 1);
        assertEquals(27, lens.focalLength35mm(4000, 3000));
        // A 16:9 frame shows the sensor's full width and less of its height.
        assertEquals((int) Math.round(5 * Math.hypot(36, 24) / Math.hypot(6.4, 3.6)),
                lens.focalLength35mm(1920, 1080));
        // The shape counts, not which way up the frame is.
        assertEquals(lens.focalLength35mm(1920, 1080), lens.focalLength35mm(1080, 1920));
        // Twice the zoom, twice the focal length.
        assertEquals((int) Math.round(10 * Math.hypot(36, 24) / Math.hypot(6.4, 3.6)),
                new LensGeometry(5, 6.4, 4.8, 2).focalLength35mm(1920, 1080));
        // A frame taller than the sensor's shape shows its full height.
        assertEquals((int) Math.round(5 * Math.hypot(36, 24) / Math.hypot(4.8, 4.8)),
                lens.focalLength35mm(1000, 1000));
        assertEquals(0, new LensGeometry(0, 6.4, 4.8, 1).focalLength35mm(1920, 1080));
        assertEquals(0, lens.focalLength35mm(0, 1080));
    }

    @Test
    public void camera2sLensIsItsActiveArray() {
        // The active array is 3/4 of the pixel array's width: so is its share of the sensor.
        LensGeometry lens = LensGeometry.ofCamera2(new float[] {5f, 9f}, new SizeF(8.533f, 4.8f),
                new Size(4000, 2250), new Rect(0, 0, 3000, 2250), 1);
        assertNotNull(lens);
        assertEquals(27, lens.focalLength35mm(4000, 3000));
        assertNull(LensGeometry.ofCamera2(null, new SizeF(6.4f, 4.8f), null, null, 1));
        assertNull(LensGeometry.ofCamera2(new float[] {5f}, null, null, null, 1));
        // Without the arrays, the whole sensor.
        assertEquals(27, LensGeometry.ofCamera2(new float[] {5f}, new SizeF(6.4f, 4.8f), null,
                null, 1).focalLength35mm(4000, 3000));
    }

    @Test
    public void theOldApisLensComesFromItsAnglesOfView() {
        // 2 tan(h/2) f and 2 tan(v/2) f: 6.4 by 4.8 mm at 5 mm.
        double h = 2 * Math.toDegrees(Math.atan(3.2 / 5));
        double v = 2 * Math.toDegrees(Math.atan(2.4 / 5));
        LensGeometry lens = LensGeometry.ofViewAngles(5, h, v, 1);
        assertNotNull(lens);
        assertEquals(27, lens.focalLength35mm(640, 480));
        assertNull(LensGeometry.ofViewAngles(5, 0, v, 1));
        assertNull(LensGeometry.ofViewAngles(5, h, 180, 1));
        assertNull(LensGeometry.ofViewAngles(0, h, v, 1));
    }

    /**
     * Every recording says which camera recorded it and its 35 mm equivalent focal length, in
     * the keys Apple's cameras write, read back through MediaTags.
     */
    @Test
    public void aRecordingSaysWhichCameraAndLensRecordedIt() throws IOException {
        File video = resource("chromium_bear_rotate_90.mp4");
        CameraView cameraView = new CameraView(ApplicationProvider.getApplicationContext());
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
        List<File> handedOn = new ArrayList<>();
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override
            public void onVideoConfirmation() {}

            @Override
            public void onVideoCaptured(File file) {
                handedOn.add(file);
            }

            @Override
            public void onFailure() {}
        });
        // As the view holds it: what notes the camera is the view's package's alone.
        ICameraModule module = new LegacyCameraModule(cameraView) {
            @Override
            protected LensGeometry getLensGeometry() {
                return new LensGeometry(5, 6.4, 4.8, 1);
            }
        };
        module.noteRecordingCamera();
        module.showVideoConfirmation(video);
        awaitHandOff(handedOn, 1);
        assertEquals(Arrays.asList(video), handedOn);

        MediaTags tags = MediaTags.open(video);
        assertEquals(RecordedMotion.BACK, tags.getVideoTag(VideoMetadata.Tag.CAMERA_IDENTIFIER));
        int[] size = tags.getVideoSize();
        assertNotNull(size);
        assertEquals(Integer.toString(new LensGeometry(5, 6.4, 4.8, 1)
                        .focalLength35mm(size[0], size[1])),
                tags.getVideoTag(VideoMetadata.Tag.CAMERA_FOCAL_LENGTH_35MM));

        // A front camera says so; a lens the backend cannot describe is left out.
        File front = resource("androidx_h265_bframes.mp4");
        ICameraModule frontModule = new LegacyCameraModule(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }
        };
        frontModule.noteRecordingCamera();
        frontModule.showVideoConfirmation(front);
        awaitHandOff(handedOn, 2);
        tags = MediaTags.open(front);
        assertEquals(RecordedMotion.FRONT, tags.getVideoTag(VideoMetadata.Tag.CAMERA_IDENTIFIER));
        assertNull(tags.getVideoTag(VideoMetadata.Tag.CAMERA_FOCAL_LENGTH_35MM));
    }

    /** The focal length is a whole number in the file, typed as one, as Apple writes it. */
    @Test
    public void theFocalLengthIsWrittenAsAWholeNumber() {
        byte[] value = VideoMetadata.metadataValue(VideoMetadata.Tag.CAMERA_FOCAL_LENGTH_35MM,
                "27");
        // Type 21, a signed big-endian integer, then the number.
        assertArrayEquals(VideoMetadata.typed(21, new byte[] {0, 0, 0, 27}), value);
    }

    // ---------- Reading it back ----------

    @Test
    public void aRecordingsMotionIsReadBack() throws IOException {
        File video = resource("androidx_h265_bframes.mp4");
        long start = 5_000_000_000L;
        List<MotionRecorder.Reading> readings = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    start + i * 5_000_000L, new double[] {i, -i, 0.5}));
        }
        readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_ACCELEROMETER,
                start + 7_000_000L, new double[] {0, 9.8, 0}));
        assertTrue(MotionRecorder.write(video, readings, start, 1, 0));
        MediaTags tags = MediaTags.open(video);
        assertTrue(tags.setVideoTag(VideoMetadata.Tag.CAMERA_IDENTIFIER, RecordedMotion.FRONT));
        assertTrue(tags.setVideoTag(VideoMetadata.Tag.CAMERA_FOCAL_LENGTH_35MM, "24"));
        tags.save();

        RecordedMotion motion = RecordedMotion.read(video);
        assertNotNull(motion);
        // The gyroscope alone, in order, on the movie's clock.
        assertEquals(40, motion.getGyroscopeTimesUs().length);
        assertEquals(0, motion.getGyroscopeTimesUs()[0]);
        assertEquals(195_000, motion.getGyroscopeTimesUs()[39]);
        assertArrayEquals(new double[] {39, -39, 0.5}, motion.getGyroscope()[39], 1e-5);
        // Every frame, B-frames in the order they are shown.
        long[] frames = motion.getFrameTimesUs();
        assertEquals(0, frames[0]);
        assertEquals(966_666, frames[frames.length - 1]);
        assertEquals(1, motion.getTimeScale(), 0);
        assertEquals(24, motion.getFocalLength35mm());
        assertTrue(motion.isFront());
        int[] upright = tags.getVideoSize();
        assertNotNull(upright);
        assertEquals(upright[0], motion.getWidth());
        assertEquals(upright[1], motion.getHeight());
        assertEquals(0, motion.getRotation());

        // A recording without motion has none to read.
        assertNull(RecordedMotion.read(resource("chromium_bear_rotate_90.mp4")));
    }

    /**
     * A recording says how long its sensor took to read each frame out, in Apple's key, and how
     * far its picture is stored turned from the sensor's, which says which way the readout runs.
     */
    @Test
    public void aRecordingSaysHowItsSensorReadEachFrameOut() throws IOException {
        File video = resource("androidx_h265_bframes.mp4");
        long start = 5_000_000_000L;
        List<MotionRecorder.Reading> readings = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    start + i * 5_000_000L, new double[] {0, 0.1, 0}));
        }
        // A 90 degree sensor stood upright by the recorder: stored a quarter turn from it.
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(start, -1, -1, false, start,
                1, 90, false, new long[0], 16_400_000L);
        assertTrue(MotionRecorder.writeQuietly(video, readings, anchors));
        MediaTags tags = MediaTags.open(video);
        assertEquals("16400", tags.getVideoTag(VideoMetadata.Tag.CAMERA_FRAME_READOUT_TIME));
        RecordedMotion motion = RecordedMotion.read(video);
        assertNotNull(motion);
        assertEquals(16_400, motion.getReadoutUs());
        assertEquals(90, motion.getPictureTurn());

        // A camera that says nothing of its readout leaves it out.
        File quiet = resource("chromium_bear_rotate_90.mp4");
        assertTrue(MotionRecorder.writeQuietly(quiet, readings, new MotionRecorder.Anchors(start,
                -1, -1, false, start, 1, 90, false, new long[0])));
        assertNull(MediaTags.open(quiet).getVideoTag(VideoMetadata.Tag.CAMERA_FRAME_READOUT_TIME));
        motion = RecordedMotion.read(quiet);
        assertNotNull(motion);
        assertEquals(0, motion.getReadoutUs());
        assertEquals(0, motion.getPictureTurn());
        assertEquals(0, RecordedMotion.wholeNumber("not a number"));
        assertEquals(0, RecordedMotion.wholeNumber("-5"));
    }

    @Test
    public void aSlowMotionRecordingSaysHowMuchItIsStretched() {
        long[] frames = new long[31];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = i * 33_333L;
        }
        // 240 frames a second shown at 30.
        assertEquals(8, RecordedMotion.timeScale("240.0", frames), 0.01);
        // Captured at the rate it is shown, or near it, it is not slowed.
        assertEquals(1, RecordedMotion.timeScale("30", frames), 0);
        assertEquals(1, RecordedMotion.timeScale("50", frames), 0);
        assertEquals(1, RecordedMotion.timeScale(null, frames), 0);
        assertEquals(1, RecordedMotion.timeScale("fast", frames), 0);
    }

    @Test
    public void aRecordingThatNamesNoLensTakesATypicalOne() {
        assertEquals(RecordedMotion.TYPICAL_FOCAL_LENGTH_35MM,
                RecordedMotion.focalLength35mm(null));
        assertEquals(RecordedMotion.TYPICAL_FOCAL_LENGTH_35MM, RecordedMotion.focalLength35mm("0"));
        assertEquals(RecordedMotion.TYPICAL_FOCAL_LENGTH_35MM,
                RecordedMotion.focalLength35mm("wide"));
        assertEquals(13, RecordedMotion.focalLength35mm(" 13"));
        assertFalse(RecordedMotion.FRONT.equals(RecordedMotion.BACK));
    }

    /** Waits for the views to hand on a number of captures, as their writes finish. */
    private static void awaitHandOff(List<?> handedOn, int count) {
        long until = System.currentTimeMillis() + 10_000;
        while (handedOn.size() < count && System.currentTimeMillis() < until) {
            ShadowLooper.idleMainLooper();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                return;
            }
        }
        assertEquals("handed on", count, handedOn.size());
    }

    private File resource(String name) throws IOException {
        File file = new File(folder.getRoot(), name);
        try (InputStream in = RecordedMotionTest.class.getResourceAsStream("/media/" + name);
                OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
        return file;
    }
}
