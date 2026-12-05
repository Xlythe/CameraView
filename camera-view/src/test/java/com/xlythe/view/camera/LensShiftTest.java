package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.Camera;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OisSample;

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
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowSensorManager;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * How far optical stabilisation moved the lens's optical centre, as a camera reports it with
 * each frame of a recording: read out of each result with the part of the sensor the frame came
 * from, kept on the gyroscope's clock, written into the recording as its own track in the stored
 * picture's pixels, and read back through MediaTags and by the stabiliser.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 37})
public class LensShiftTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    /** A 16:9 region of the sensor, in pixels of its active array. */
    private static final float REGION_WIDTH = 4000;

    /** That region's height. */
    private static final float REGION_HEIGHT = 2250;

    private Context context;
    private MotionRecorder recorder;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        ShadowSensorManager.reset();
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        shadowOf(sensors).addSensor(SensorBuilder.newBuilder()
                .setType(Sensor.TYPE_GYROSCOPE).build());
        recorder = new MotionRecorder(context);
        // The old API's module asks its camera which way it faces as a recording starts.
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
    }

    @After
    public void tearDown() {
        recorder.discard();
        ShadowCamera.clearCameraInfo();
    }

    @Test
    public void shiftsAreKeptOnlyWhileRecording() {
        recorder.onLensShifts(new long[] {1_000}, new float[] {1}, new float[] {2},
                REGION_WIDTH, REGION_HEIGHT, 0, 0);
        recorder.start(90, false, 1, 90);
        recorder.onLensShifts(new long[] {2_000, 3_000}, new float[] {0.5f, -0.25f},
                new float[] {1.5f, 2}, REGION_WIDTH, REGION_HEIGHT, 0, 0);
        recorder.stop();
        recorder.onLensShifts(new long[] {4_000}, new float[] {9}, new float[] {9},
                REGION_WIDTH, REGION_HEIGHT, 0, 0);

        List<MotionRecorder.LensShift> shifts = recorder.takeLensShifts();

        assertEquals(2, shifts.size());
        assertEquals(2_000, shifts.get(0).timeNs);
        assertEquals(0.5f, shifts.get(0).x, 0);
        assertEquals(1.5f, shifts.get(0).y, 0);
        assertEquals(-0.25f, shifts.get(1).x, 0);
        assertEquals(REGION_WIDTH, shifts.get(0).regionWidth, 0);
        assertEquals(REGION_HEIGHT, shifts.get(1).regionHeight, 0);
        assertTrue("handed over once", recorder.takeLensShifts().isEmpty());
    }

    /**
     * Shifts measured while the recorder was paused are left out, and those after the pause move
     * back by what the recording leaves out of it, as the readings do.
     */
    @Test
    public void shiftsFromAPauseAreLeftOutAndThoseAfterItMovedBack() {
        long second = 1_000_000_000L;
        recorder.start(90, false, 1, 90);
        recorder.onRecorderStarted(10 * second);
        recorder.onRecorderPaused(12 * second);
        recorder.onRecorderResumed(14 * second, 30_000_000L);
        recorder.onLensShifts(new long[] {11 * second, 13 * second, 15 * second},
                new float[] {1, 2, 3}, new float[] {1, 2, 3}, REGION_WIDTH, REGION_HEIGHT, 0, 0);

        List<MotionRecorder.LensShift> shifts = recorder.takeLensShifts();

        assertEquals(2, shifts.size());
        assertEquals("before the pause, as measured", 11 * second, shifts.get(0).timeNs);
        assertEquals("after it, less the pause the recording left out",
                15 * second - (2 * second - 30_000_000L), shifts.get(1).timeNs);
        assertEquals(3, shifts.get(1).x, 0);
    }

    @Test
    public void theReadingsAreHandedOverWithoutTheShifts() {
        recorder.start(90, false, 1, 90);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000, new float[] {1, 0, 0});
        recorder.onLensShifts(new long[] {2_000}, new float[] {1}, new float[] {2},
                REGION_WIDTH, REGION_HEIGHT, 0, 0);

        // As a finished recording takes them: the readings first, then the shifts.
        assertEquals(1, recorder.takeReadings().size());
        assertEquals(1, recorder.takeLensShifts().size());
    }

    @Test
    public void shiftsWithoutARegionAreLeftOut() {
        recorder.start(90, false, 1, 90);
        recorder.onLensShifts(new long[] {1}, new float[] {1}, new float[] {1}, 0, REGION_HEIGHT,
                0, 0);
        recorder.onLensShifts(new long[] {1}, new float[] {1}, new float[] {1}, REGION_WIDTH,
                Float.NaN, 0, 0);
        assertTrue(recorder.takeLensShifts().isEmpty());
    }

    @Test
    public void aCameraOnTheMonotonicClockIsMovedToTheGyroscopes() {
        recorder.start(90, false, 1, 90);
        // The device slept for five seconds, which the monotonic clock did not count.
        long monotonicNow = 20_000_000_000L;
        long elapsedNow = 25_000_000_000L;

        recorder.onLensShifts(new long[] {monotonicNow - 1_000_000}, new float[] {1},
                new float[] {1}, REGION_WIDTH, REGION_HEIGHT, monotonicNow, elapsedNow);
        recorder.onLensShifts(new long[] {elapsedNow - 2_000_000}, new float[] {1},
                new float[] {1}, REGION_WIDTH, REGION_HEIGHT, monotonicNow, elapsedNow);

        List<MotionRecorder.LensShift> shifts = recorder.takeLensShifts();
        assertEquals(elapsedNow - 1_000_000, shifts.get(0).timeNs);
        assertEquals("already on the gyroscope's clock", elapsedNow - 2_000_000,
                shifts.get(1).timeNs);
    }

    @Test
    public void aNewRecordingAndADiscardForgetTheShifts() {
        recorder.start(90, false, 1, 90);
        recorder.onLensShifts(new long[] {1}, new float[] {1}, new float[] {1}, REGION_WIDTH,
                REGION_HEIGHT, 0, 0);
        recorder.start(90, false, 1, 90);
        assertTrue(recorder.takeLensShifts().isEmpty());

        recorder.onLensShifts(new long[] {1}, new float[] {1}, new float[] {1}, REGION_WIDTH,
                REGION_HEIGHT, 0, 0);
        recorder.discard();
        assertTrue(recorder.takeLensShifts().isEmpty());
    }

    @Test
    public void unevenArraysKeepOnlyWhatEachHas() {
        recorder.start(90, false, 1, 90);
        recorder.onLensShifts(new long[] {1, 2, 3}, new float[] {1, 2}, new float[] {1, 2, 3},
                REGION_WIDTH, REGION_HEIGHT, 0, 0);
        assertEquals(2, recorder.takeLensShifts().size());
    }

    @Test
    public void aResultsSamplesReachTheModule() {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        when(result.get(CaptureResult.STATISTICS_OIS_SAMPLES)).thenReturn(new OisSample[] {
                new OisSample(5_000, 0.75f, -1.25f), new OisSample(6_000, 0.5f, -1f)});
        when(result.get(CaptureResult.SCALER_CROP_REGION)).thenReturn(
                new Rect(100, 200, 4100, 2450));
        CameraView view = new CameraView(context);
        ICameraModule module = new LegacyCameraModule(view);
        module.startRecordingMotion();
        MotionRecorder motion = motionOf(module);

        LensShifts.report(module, result);

        List<MotionRecorder.LensShift> shifts = motion.takeLensShifts();
        assertEquals(2, shifts.size());
        assertEquals(0.75f, shifts.get(0).x, 0);
        assertEquals(-1f, shifts.get(1).y, 0);
        assertEquals("the crop region's", REGION_WIDTH, shifts.get(0).regionWidth, 0);
        assertEquals(REGION_HEIGHT, shifts.get(1).regionHeight, 0);
        module.stopRecordingMotion();
    }

    @Test
    @Config(sdk = 37)
    public void aZoomRatioNarrowsTheRegion() {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        when(result.get(CaptureResult.STATISTICS_OIS_SAMPLES)).thenReturn(new OisSample[] {
                new OisSample(5_000, 1, 1)});
        when(result.get(CaptureResult.SCALER_CROP_REGION)).thenReturn(
                new Rect(0, 0, 4000, 2250));
        when(result.get(CaptureResult.CONTROL_ZOOM_RATIO)).thenReturn(2f);
        ICameraModule module = new LegacyCameraModule(new CameraView(context));
        module.startRecordingMotion();

        LensShifts.report(module, result);

        List<MotionRecorder.LensShift> shifts = motionOf(module).takeLensShifts();
        assertEquals(2000, shifts.get(0).regionWidth, 0);
        assertEquals(1125, shifts.get(0).regionHeight, 0);
        module.stopRecordingMotion();
    }

    @Test
    public void aResultWithoutACropRegionReportsNothing() {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        when(result.get(CaptureResult.STATISTICS_OIS_SAMPLES)).thenReturn(new OisSample[] {
                new OisSample(5_000, 1, 1)});
        ICameraModule module = new LegacyCameraModule(new CameraView(context));
        module.startRecordingMotion();

        LensShifts.report(module, result);

        assertTrue(motionOf(module).takeLensShifts().isEmpty());
        module.stopRecordingMotion();
    }

    // ---------- The stored picture's pixels ----------

    @Test
    public void aShiftIsScaledToTheStoredPicture() {
        MotionRecorder.LensShift shift = shift(0, 10, -5, REGION_WIDTH, REGION_HEIGHT);
        // 1920 of the picture's pixels across 4000 of the sensor's: 0.48 each.
        assertArrayEquals(new double[] {4.8, -2.4},
                MotionRecorder.storedShift(shift, 1920, 1080, 0, false), 1e-6);
        // A 4:3 region is cropped to the 16:9 picture's shape: its width fills the picture.
        assertArrayEquals(new double[] {4.8, -2.4}, MotionRecorder.storedShift(
                shift(0, 10, -5, 4000, 3000), 1920, 1080, 0, false), 1e-6);
        // A 4:3 picture is cut from a 16:9 region's middle: the region's height fills it, 1080
        // of its pixels across 2250 of the sensor's.
        assertArrayEquals(new double[] {4.8, -2.4},
                MotionRecorder.storedShift(shift, 1440, 1080, 0, false), 1e-6);
        assertArrayEquals(new double[] {3.6, -1.8},
                MotionRecorder.storedShift(shift, 1440, 810, 0, false), 1e-6);
    }

    @Test
    public void aShiftTurnsAndMirrorsWithTheStoredPicture() {
        MotionRecorder.LensShift shift = shift(0, 10, -5, REGION_WIDTH, REGION_HEIGHT);
        // Stood upright by the recorder a quarter turn clockwise: the sensor's x is now down
        // the picture, and its y to the left.
        assertArrayEquals(new double[] {2.4, 4.8},
                MotionRecorder.storedShift(shift, 1080, 1920, 90, false), 1e-6);
        assertArrayEquals(new double[] {-4.8, 2.4},
                MotionRecorder.storedShift(shift, 1920, 1080, 180, false), 1e-6);
        assertArrayEquals(new double[] {-2.4, -4.8},
                MotionRecorder.storedShift(shift, 1080, 1920, 270, false), 1e-6);
        // Stored mirrored, as a front camera's preview is: what moved right moves left.
        assertArrayEquals(new double[] {-4.8, -2.4},
                MotionRecorder.storedShift(shift, 1920, 1080, 0, true), 1e-6);
        assertArrayEquals(new double[] {-2.4, 4.8},
                MotionRecorder.storedShift(shift, 1080, 1920, 90, true), 1e-6);
    }

    // ---------- The track ----------

    @Test
    public void aSampleIsLaidOutLittleEndianAfterAReservedShort() {
        byte[] sample = LensShiftTrack.encode(1.5f, -2.25f);
        assertEquals(10, sample.length);
        ByteBuffer in = ByteBuffer.wrap(sample).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0, in.getShort());
        assertEquals(1.5f, in.getFloat(), 0);
        assertEquals(-2.25f, in.getFloat(), 0);

        MediaTags.LensShiftSample decoded = LensShiftTrack.decode(sample, 20_000);
        assertNotNull(decoded);
        assertEquals(1.5f, decoded.getX(), 0);
        assertEquals(-2.25f, decoded.getY(), 0);
        assertEquals(20_000, decoded.getTime(TimeUnit.MICROSECONDS));
        assertEquals(20, decoded.getTime(TimeUnit.MILLISECONDS));
        assertEquals(20_000_000, decoded.getTime(TimeUnit.NANOSECONDS));
        assertEquals(null, LensShiftTrack.decode(Arrays.copyOf(sample, 9), 0));
    }

    @Test
    public void aRecordingKeepsItsShiftsInTheStoredPicturesPixels() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        MediaTags before = MediaTags.open(video);
        assertTrue(before.getLensShiftSamples().isEmpty());
        assertEquals(0, before.getRotation());
        int[] size = before.getVideoSize();
        assertNotNull(size);

        long start = 5_000_000_000L;
        // A region twice the picture's size each way: half a pixel of the picture each.
        float regionWidth = size[0] * 2;
        float regionHeight = size[1] * 2;
        List<MotionRecorder.LensShift> shifts = new ArrayList<>();
        shifts.add(shift(start + 20_000_000L, 4, -2, regionWidth, regionHeight));
        // From before the recording started, and out of order.
        shifts.add(0, shift(start - 1_000_000L, 9, 9, regionWidth, regionHeight));
        shifts.add(0, shift(start + 10_000_000L, 2, 6, regionWidth, regionHeight));
        assertTrue(MotionRecorder.writeLensShifts(video, shifts, start, 1, 0, false));

        MediaTags tags = MediaTags.open(video);
        assertArrayEquals(size, tags.getVideoSize());
        List<MediaTags.LensShiftSample> samples = tags.getLensShiftSamples();
        assertEquals(2, samples.size());
        assertEquals(10_000, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(1, samples.get(0).getX(), 1e-6);
        assertEquals(3, samples.get(0).getY(), 1e-6);
        assertEquals(20, samples.get(1).getTime(TimeUnit.MILLISECONDS));
        assertEquals(2, samples.get(1).getX(), 1e-6);
        assertEquals(-1, samples.get(1).getY(), 1e-6);
        assertTrue("not mistaken for a motion track", tags.getMotionSamples().isEmpty());

        // A recording has one lens-shift track.
        assertFalse(MotionRecorder.writeLensShifts(video, shifts, start, 1, 0, false));
    }

    @Test
    public void bothTracksAreWrittenAndReadApart() throws IOException {
        File video = copy("chromium_bear_rotate_90.mp4");
        MediaTags before = MediaTags.open(video);
        assertEquals(90, before.getRotation());
        int[] upright = before.getVideoSize();
        assertNotNull(upright);
        long start = 5_000_000_000L;
        List<MotionRecorder.Reading> readings = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    start + i * 5_000_000L, new double[] {i, 0, 0}));
        }
        // The stored picture is the sensor's, tagged to turn a quarter: no turn of the shift,
        // and the region exactly the stored picture's size.
        List<MotionRecorder.LensShift> shifts = Collections.singletonList(shift(
                start + 15_000_000L, 3, -4, upright[1], upright[0]));
        MotionRecorder.Anchors portrait = new MotionRecorder.Anchors(start, -1, -1, false,
                start, 1, 90, false, new long[0]);

        assertTrue(MotionRecorder.writeQuietly(video, readings, shifts, portrait));

        MediaTags tags = MediaTags.open(video);
        assertEquals(10, tags.getMotionSamples().size());
        List<MediaTags.LensShiftSample> samples = tags.getLensShiftSamples();
        assertEquals(1, samples.size());
        assertEquals(15_000 + Mp4Container.firstVideoFrameUs(video),
                samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(3, samples.get(0).getX(), 1e-5);
        assertEquals(-4, samples.get(0).getY(), 1e-5);
        assertEquals(90, tags.getRotation());
    }

    @Test
    public void shiftsAreWrittenWithoutAGyroscope() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        int[] size = MediaTags.open(video).getVideoSize();
        long start = 5_000_000_000L;
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(start, -1, -1, false, start,
                1, 0, false, new long[0]);

        assertFalse("no motion track", MotionRecorder.writeQuietly(video,
                Collections.<MotionRecorder.Reading>emptyList(), Collections.singletonList(
                        shift(start + 1_000_000L, 1, 1, size[0], size[1])), anchors));

        assertTrue(MediaTags.open(video).getMotionSamples().isEmpty());
        assertEquals(1, MediaTags.open(video).getLensShiftSamples().size());
    }

    @Test
    public void theStabiliserReadsTheShifts() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        int[] size = MediaTags.open(video).getVideoSize();
        long start = 5_000_000_000L;
        List<MotionRecorder.Reading> readings = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    start + i * 5_000_000L, new double[] {0, 0.1, 0}));
        }
        List<MotionRecorder.LensShift> shifts = Arrays.asList(
                shift(start + 2_000_000L, 1, 2, size[0], size[1]),
                shift(start + 4_000_000L, -3, 4, size[0], size[1]));
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(start, -1, -1, false, start,
                1, 0, false, new long[0]);
        assertTrue(MotionRecorder.writeQuietly(video, readings, shifts, anchors));

        RecordedMotion motion = RecordedMotion.read(video);

        assertNotNull(motion);
        assertArrayEquals(new long[] {2_000, 4_000}, motion.getLensShiftTimesUs());
        assertArrayEquals(new double[] {1, 2}, motion.getLensShifts()[0], 1e-6);
        assertArrayEquals(new double[] {-3, 4}, motion.getLensShifts()[1], 1e-6);
    }

    private static MotionRecorder.LensShift shift(long timeNs, float x, float y,
            float regionWidth, float regionHeight) {
        return new MotionRecorder.LensShift(timeNs, x, y, regionWidth, regionHeight);
    }

    private File copy(String name) throws IOException {
        File file = folder.newFile(name);
        try (InputStream in = LensShiftTest.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            Files.copy(in, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
    }

    @Test
    public void aResultWithoutSamplesReportsNothing() {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        when(result.get(CaptureResult.SCALER_CROP_REGION)).thenReturn(
                new Rect(0, 0, 4000, 2250));
        CameraView view = new CameraView(context);
        ICameraModule module = new LegacyCameraModule(view);
        module.startRecordingMotion();

        LensShifts.report(module, result);
        when(result.get(CaptureResult.STATISTICS_OIS_SAMPLES)).thenReturn(new OisSample[0]);
        LensShifts.report(module, result);

        assertTrue(motionOf(module).takeLensShifts().isEmpty());
        module.stopRecordingMotion();
    }

    /** The module's motion recorder, made by its first recording. */
    private static MotionRecorder motionOf(ICameraModule module) {
        try {
            Field field = ICameraModule.class.getDeclaredField("mMotion");
            field.setAccessible(true);
            return (MotionRecorder) field.get(module);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
