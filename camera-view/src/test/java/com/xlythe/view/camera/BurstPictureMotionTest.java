package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.Camera;
import android.os.SystemClock;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A burst picture keeps the camera's motion over its own exposure in its XMP, as MediaTags reads
 * it back: laid out one sample to an entry, written into JPEG, HEIF and DNG alike, and timed from
 * the exposure the camera reported, or for the old camera API, from its shutter and the
 * picture's own Exif.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class BurstPictureMotionTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private ICameraModule module;
    private MotionHistory history;
    private long start;

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
        module = new LegacyCameraModule(new CameraView(context));
        history = module.motionHistory();
        history.hold();
        module.noteBurstCamera();
        start = SystemClock.elapsedRealtimeNanos();
    }

    @After
    public void tearDown() {
        history.release();
        ShadowCamera.clearCameraInfo();
    }

    // ---------- The entries ----------

    @Test
    public void eachSampleIsItsTypeTimeAndValues() {
        List<MediaTags.MotionSample> samples = Arrays.asList(
                new MediaTags.MotionSample(MediaTags.MotionSample.TYPE_EXPOSURE, 0,
                        new double[] {20_000_000, 10_000_000}),
                new MediaTags.MotionSample(MediaTags.MotionSample.TYPE_GYROSCOPE, -1_500,
                        new double[] {0.25, -0.5, 0.125}),
                new MediaTags.MotionSample(MediaTags.MotionSample.TYPE_ACCELEROMETER, 4_000,
                        new double[] {0, 9.75, -0.5}));

        List<String> entries = PictureMotion.format(samples);

        assertEquals(Arrays.asList("1 0 20000000 10000000", "2 -1500 0.25 -0.5 0.125",
                "3 4000 0.0 9.75 -0.5"), entries);
        List<MediaTags.MotionSample> read = PictureMotion.parse(entries);
        assertEquals(3, read.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(samples.get(i).getType(), read.get(i).getType());
            assertEquals(samples.get(i).getTime(TimeUnit.MICROSECONDS),
                    read.get(i).getTime(TimeUnit.MICROSECONDS));
            assertArrayEquals(samples.get(i).getValues(), read.get(i).getValues(), 0);
        }
    }

    @Test
    public void anEntryThatIsNotAWholeSampleIsLeftOut() {
        List<MediaTags.MotionSample> read = PictureMotion.parse(Arrays.asList(
                "2 100 1 2", "2 100 1 2 3 4", "9 100 1 2 3", "2 x 1 2 3", "", "2",
                "  2   200  1 2 3  "));

        assertEquals(1, read.size());
        assertEquals(200, read.get(0).getTime(TimeUnit.MICROSECONDS));
        assertArrayEquals(new double[] {1, 2, 3}, read.get(0).getValues(), 0);
    }

    // ---------- The file ----------

    @Test
    public void jpegHeifAndDngKeepThePicturesMotion() throws IOException {
        List<MediaTags.MotionSample> samples = Arrays.asList(
                new MediaTags.MotionSample(MediaTags.MotionSample.TYPE_EXPOSURE, 0,
                        new double[] {8_000_000, 0}),
                new MediaTags.MotionSample(MediaTags.MotionSample.TYPE_GYROSCOPE, 2_500,
                        new double[] {0.5f, 0, -0.25f}));
        for (String name : new String[] {"skia_grayscale.jpg", "androidx_sample_still_photo.heic",
                "cameraview_s25_dngcreator_crop.dng"}) {
            File picture = copy(name);
            assertTrue(name, MediaTags.open(picture).getMotionSamples().isEmpty());

            MediaTags tags = MediaTags.open(picture);
            assertTrue(name, tags.setPictureMotion(samples));
            tags.save();

            List<MediaTags.MotionSample> read = MediaTags.open(picture).getMotionSamples();
            assertEquals(name, 2, read.size());
            assertEquals(name, MediaTags.MotionSample.TYPE_EXPOSURE, read.get(0).getType());
            assertEquals(name, 2, read.get(1).getTime(TimeUnit.MILLISECONDS));
            assertEquals(name, 2_500_000, read.get(1).getTime(TimeUnit.NANOSECONDS));
            assertArrayEquals(name, new double[] {0.5, 0, -0.25}, read.get(1).getValues(), 0);
        }
    }

    @Test
    public void aBurstPictureIsWrittenWithTheMotionOverItsExposure() throws IOException {
        // Every 5 ms, from 50 ms before the picture to 100 ms after: a turn about the device's x.
        for (long t = start - 50_000_000L; t <= start + 100_000_000L; t += 5_000_000L) {
            history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, t, new float[] {0.5f, 0, 0});
        }
        File picture = copy("skia_grayscale.jpg");
        assertEquals(0, MediaTags.open(picture).getRotation());

        module.onPictureExposed(picture, start, 20_000_000L, 10_000_000L);
        module.writePictureMotion(picture);

        List<MediaTags.MotionSample> samples = MediaTags.open(picture).getMotionSamples();
        assertEquals(MediaTags.MotionSample.TYPE_EXPOSURE, samples.get(0).getType());
        assertArrayEquals(new double[] {20_000_000, 10_000_000}, samples.get(0).getValues(), 0);
        // From 10 ms before the first row to 10 ms after the last row's exposure.
        assertEquals(1 + 11, samples.size());
        assertEquals(-10, samples.get(1).getTime(TimeUnit.MILLISECONDS));
        assertEquals(40, samples.get(samples.size() - 1).getTime(TimeUnit.MILLISECONDS));
        // The file is not turned, so the picture is the upright one: the sensor's, a quarter
        // turn from upright, turned with it, which brings the device's x back to the picture's.
        assertArrayEquals(new double[] {0.5, 0, 0}, samples.get(1).getValues(), 1e-6);
    }

    @Test
    public void theOldApisShutterAndTheFilesExposureTimeTheMotion() throws IOException {
        long shutter = SystemClock.elapsedRealtimeNanos();
        for (long t = shutter - 50_000_000L; t <= shutter + 100_000_000L; t += 5_000_000L) {
            history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, t, new float[] {0, 0, 1});
        }
        File picture = copy("skia_grayscale.jpg");
        MediaTags exif = MediaTags.open(picture);
        assertTrue(exif.setExifTag(0x829A, Exif.TYPE_RATIONAL, "1/50"));
        exif.save();

        module.onPictureShutter(picture);
        module.writePictureMotion(picture);

        List<MediaTags.MotionSample> samples = MediaTags.open(picture).getMotionSamples();
        assertNotNull(samples);
        // A 20 ms exposure, and no rolling shutter it can tell.
        assertArrayEquals(new double[] {20_000_000, 0}, samples.get(0).getValues(), 0);
        long last = samples.get(samples.size() - 1).getTime(TimeUnit.MICROSECONDS);
        assertTrue("readings up to 10 ms past the exposure: " + last,
                last > 20_000 && last <= 30_000);
        assertTrue(samples.get(1).getTime(TimeUnit.MICROSECONDS) >= -10_000);
    }

    @Test
    public void aPictureWithoutAKnownExposureIsLeftAsItIs() throws IOException {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start, new float[] {1, 0, 0});
        File picture = copy("skia_grayscale.jpg");
        byte[] before = Files.readAllBytes(picture.toPath());

        module.writePictureMotion(picture);

        assertArrayEquals(before, Files.readAllBytes(picture.toPath()));
        assertEquals(Collections.emptyList(), MediaTags.open(picture).getMotionSamples());
    }

    @Test
    public void onlyAPictureWithReadingsIsFinished() throws IOException {
        File picture = copy("skia_grayscale.jpg");
        module.onPictureExposed(picture, start, 1_000_000L, 0);
        assertNull("nothing has been read", module.pictureMotionWriter(picture));

        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start, new float[] {1, 0, 0});
        Runnable writer = module.pictureMotionWriter(picture);
        assertNotNull(writer);
        writer.run();
        assertEquals(2, MediaTags.open(picture).getMotionSamples().size());
    }

    /**
     * A picture written before the camera says how it was exposed, as the last of a burst can
     * be, waits for its exposure and keeps the motion over it.
     */
    @Test
    public void aPictureWrittenBeforeItsExposureWaitsForIt() throws Exception {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start, new float[] {1, 0, 0});
        File picture = copy("skia_grayscale.jpg");
        Runnable writer = module.pictureMotionWriter(picture);
        assertNotNull("its exposure is still to come", writer);

        Thread writing = new Thread(writer);
        writing.start();
        // Long enough for a writer that did not wait to have finished with nothing to write.
        Thread.sleep(100);
        module.onPictureExposed(picture, start, 1_000_000L, 0);
        writing.join(ICameraModule.MOTION_WAIT_MILLIS * 5);

        assertFalse(writing.isAlive());
        assertEquals(2, MediaTags.open(picture).getMotionSamples().size());
    }

    /**
     * A picture written before the end of its exposure has been read waits for those readings,
     * which come in a little after they were read, and keeps them.
     */
    @Test
    public void aPictureWrittenBeforeItsLastReadingsWaitsForThem() throws Exception {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start - 5_000_000L,
                new float[] {1, 0, 0});
        File picture = copy("skia_grayscale.jpg");
        // A 1 ms exposure, whose readings run to 11 ms after its start.
        module.onPictureExposed(picture, start, 1_000_000L, 0);
        Runnable writer = module.pictureMotionWriter(picture);
        assertNotNull(writer);

        Thread writing = new Thread(writer);
        writing.start();
        Thread.sleep(100);
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start + 5_000_000L,
                new float[] {1, 0, 0});
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start + 15_000_000L,
                new float[] {1, 0, 0});
        writing.join(ICameraModule.MOTION_WAIT_MILLIS * 5);

        assertFalse(writing.isAlive());
        List<MediaTags.MotionSample> samples = MediaTags.open(picture).getMotionSamples();
        assertEquals("the exposure, and the readings 5 ms either side of its start",
                3, samples.size());
        assertEquals(5, samples.get(2).getTime(TimeUnit.MILLISECONDS));
    }

    /** A picture whose exposure never comes is left as it was written, once the wait is up. */
    @Test
    public void aPictureWhoseExposureNeverComesIsLeftAsItIs() throws IOException {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start, new float[] {1, 0, 0});
        File picture = copy("skia_grayscale.jpg");
        byte[] before = Files.readAllBytes(picture.toPath());
        Runnable writer = module.pictureMotionWriter(picture);
        assertNotNull(writer);

        long started = System.nanoTime();
        writer.run();

        assertTrue("it waited for the exposure", System.nanoTime() - started
                >= TimeUnit.MILLISECONDS.toNanos(ICameraModule.MOTION_WAIT_MILLIS));
        assertArrayEquals(before, Files.readAllBytes(picture.toPath()));
    }

    private File copy(String name) throws IOException {
        File file = folder.newFile(name);
        try (InputStream in = BurstPictureMotionTest.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            Files.copy(in, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
    }
}
