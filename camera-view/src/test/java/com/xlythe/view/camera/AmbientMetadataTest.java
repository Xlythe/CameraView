package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.Camera;
import android.hardware.Sensor;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

import com.xlythe.view.camera.legacy.LegacyCameraModule;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorEventBuilder;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowSensorManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The ambient conditions in a capture's metadata: written where each belongs, Exif or XMP, read
 * back through MediaTags, and recorded by a capture from the sensors the device has.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class AmbientMetadataTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private static final AmbientConditions OUTSIDE = new AmbientConditions.Builder()
            .setIlluminance(12_500)
            .setPressure(1013.25)
            .setTemperature(-3.5)
            .setHumidity(81)
            .build();

    private Context context;
    private ShadowSensorManager sensors;
    private CameraView cameraView;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        sensors = Shadows.shadowOf(
                (SensorManager) context.getSystemService(Context.SENSOR_SERVICE));
        cameraView = new CameraView(context);
    }

    @After
    public void tearDown() {
        cameraView.getAmbientSensors().stop();
    }

    @Test
    public void aPictureKeepsWhatExifDefinesThereAndTheLightInXmp() throws IOException {
        File picture = jpeg();
        MediaTags tags = MediaTags.open(picture);
        assertTrue(tags.setAmbientConditions(OUTSIDE));
        tags.save();

        MediaTags read = MediaTags.open(picture);
        assertEquals(OUTSIDE, read.getAmbientConditions());
        assertNotNull("the temperature is Exif's own",
                read.getExifTag(ExifTags.TAG_TEMPERATURE));
        assertEquals("12500000/1000", read.getXmp(Xmp.NS_CAMERA_VIEW, "Illuminance"));
    }

    @Test
    public void aVideoKeepsThemAllInXmp() throws IOException {
        File video = resource("chromium_bear_rotate_90.mp4");
        MediaTags tags = MediaTags.open(video);
        assertTrue(tags.setAmbientConditions(OUTSIDE));
        tags.save();

        MediaTags read = MediaTags.open(video);
        assertEquals(OUTSIDE, read.getAmbientConditions());
        assertEquals("-3500/1000", read.getXmp(Xmp.NS_EXIF_EX, "Temperature"));
        assertEquals("1013250/1000", read.getXmp(Xmp.NS_EXIF_EX, "Pressure"));
    }

    @Test
    public void theLightAloneIsKeptAndRemoved() throws IOException {
        File picture = jpeg();
        AmbientConditions dark = new AmbientConditions.Builder().setIlluminance(0.5).build();
        MediaTags tags = MediaTags.open(picture);
        assertTrue(tags.setAmbientConditions(dark));
        tags.save();
        assertEquals(dark, MediaTags.open(picture).getAmbientConditions());

        tags = MediaTags.open(picture);
        assertTrue(tags.setAmbientConditions(null));
        tags.save();
        assertNull(MediaTags.open(picture).getAmbientConditions());
        assertNull(MediaTags.open(picture).getXmp(Xmp.NS_CAMERA_VIEW, "Illuminance"));
    }

    @Test
    public void theConditionsAreCopiedWithTheRestOfTheMetadata() throws IOException {
        File picture = jpeg();
        MediaTags tags = MediaTags.open(picture);
        tags.setAmbientConditions(OUTSIDE);
        tags.save();
        File copy = jpeg();

        MediaTags destination = MediaTags.open(copy);
        MediaTags.open(picture).copyTo(destination);
        destination.save();

        assertEquals(OUTSIDE, MediaTags.open(copy).getAmbientConditions());
    }

    @Test
    public void aReadingNoFieldCanHoldIsRefusedWithNothingChanged() throws IOException {
        // The API 37 emulator's temperature, which once came back from an MP4 as -9.2e15.
        AmbientConditions sentinel = new AmbientConditions.Builder().setTemperature(-1e30)
                .setPressure(1000).build();
        AmbientConditions negativeHumidity = new AmbientConditions.Builder().setHumidity(-5)
                .build();
        AmbientConditions infiniteLight = new AmbientConditions.Builder()
                .setIlluminance(Double.POSITIVE_INFINITY).build();
        AmbientConditions blinding = new AmbientConditions.Builder().setIlluminance(1e20).build();
        for (File file : new File[] {resource("chromium_bear_rotate_90.mp4"), jpeg()}) {
            MediaTags tags = MediaTags.open(file);
            assertTrue(tags.setAmbientConditions(OUTSIDE));
            tags.save();

            for (AmbientConditions unholdable : new AmbientConditions[] {sentinel,
                    negativeHumidity, infiniteLight, blinding}) {
                tags = MediaTags.open(file);
                assertFalse(file.getName() + " refuses " + unholdable,
                        tags.setAmbientConditions(unholdable));
                tags.save();
                assertEquals("and keeps what it had", OUTSIDE,
                        MediaTags.open(file).getAmbientConditions());
            }
        }
    }

    @Test
    public void aRationalOfThousandthsRefusesWhatItCannotHold() {
        assertEquals("-3500/1000", MediaTags.rational(-3.5));
        assertEquals("12500000/1000", MediaTags.rational(12_500));
        assertEquals("9200000000000000000/1000", MediaTags.rational(9.2e15));
        assertNull("its numerator would saturate", MediaTags.rational(1e16));
        assertNull(MediaTags.rational(-1e30));
        assertNull(MediaTags.rational(Double.NEGATIVE_INFINITY));
        assertNull(MediaTags.rational(Double.NaN));
    }

    @Test
    public void theConditionsKnowTheirReadings() {
        assertEquals(12_500, OUTSIDE.getIlluminance(), 0);
        assertTrue(OUTSIDE.toString().contains("illuminance=12500.0"));
        assertEquals(OUTSIDE.hashCode(), new AmbientConditions.Builder().setIlluminance(12_500)
                .setPressure(1013.25).setTemperature(-3.5).setHumidity(81).build().hashCode());
        assertTrue(!OUTSIDE.equals(new AmbientConditions.Builder().setPressure(1013.25)
                .setTemperature(-3.5).setHumidity(81).build()));
    }

    @Test
    public void aPictureRecordsTheSensorsAtItsCapture() throws IOException {
        Sensor light = add(Sensor.TYPE_LIGHT);
        Sensor humidity = add(Sensor.TYPE_RELATIVE_HUMIDITY);
        cameraView.getAmbientSensors().start();
        report(light, 640f);
        report(humidity, 55f);
        File picture = jpeg();
        List<AmbientConditions> handedOn = listenForPictures();

        new LegacyCameraModule(cameraView).showImageConfirmation(picture);
        awaitHandOff(handedOn, 1);

        AmbientConditions recorded = handedOn.get(0);
        assertNotNull("written before the picture is handed on", recorded);
        assertEquals(640, recorded.getIlluminance(), 1e-3);
        assertEquals(55, recorded.getHumidity(), 1e-3);
        assertTrue("the device has no barometer", Double.isNaN(recorded.getPressure()));
    }

    @Test
    public void everyFileOfAPictureRecordsThem() throws IOException {
        Sensor pressure = add(Sensor.TYPE_PRESSURE);
        cameraView.getAmbientSensors().start();
        report(pressure, 1002f);
        File first = jpeg();
        File second = jpeg();
        List<AmbientConditions> handedOn = listenForPictures();

        new LegacyCameraModule(cameraView).showImageConfirmation(first,
                Arrays.asList(first, second));
        awaitHandOff(handedOn, 1);

        assertEquals(1002, MediaTags.open(first).getAmbientConditions().getPressure(), 1e-3);
        assertEquals(1002, MediaTags.open(second).getAmbientConditions().getPressure(), 1e-3);
    }

    @Test
    public void picturesAreHandedOnInTheOrderTheyArrived() throws IOException {
        Sensor light = add(Sensor.TYPE_LIGHT);
        cameraView.getAmbientSensors().start();
        report(light, 10f);
        File first = jpeg();
        File second = jpeg();
        List<File> order = new ArrayList<>();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override
            public void onImageConfirmation() {}

            @Override
            public void onImageCaptured(File file) {
                order.add(file);
            }

            @Override
            public void onFailure() {}
        });
        LegacyCameraModule module = new LegacyCameraModule(cameraView);

        module.showImageConfirmation(first);
        // The light goes out, so the second has nothing to write, but still waits its turn.
        cameraView.getAmbientSensors().stop();
        module.showImageConfirmation(second);
        awaitHandOff(order, 2);

        assertEquals(Arrays.asList(first, second), order);
        assertNull(MediaTags.open(second).getAmbientConditions());
    }

    @Test
    public void aVideoRecordsTheSensorsWithTheRestOfItsMetadata() throws IOException {
        Sensor temperature = add(Sensor.TYPE_AMBIENT_TEMPERATURE);
        cameraView.getAmbientSensors().start();
        report(temperature, 30f);
        File video = resource("chromium_bear_rotate_90.mp4");
        List<AmbientConditions> handedOn = new ArrayList<>();
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override
            public void onVideoConfirmation() {}

            @Override
            public void onVideoCaptured(File file) {
                handedOn.add(conditionsOf(file));
            }

            @Override
            public void onFailure() {}
        });

        new LegacyCameraModule(cameraView).showVideoConfirmation(video);
        awaitHandOff(handedOn, 1);

        assertEquals(30, handedOn.get(0).getTemperature(), 1e-3);
        assertNotNull("the device is recorded too", MediaTags.open(video).getMake());
    }

    /**
     * A video that recorded the camera's motion keeps that track and its conditions both: the
     * track is written first, off the main thread, and the conditions after it, before the app
     * hears of the video.
     */
    @Test
    public void aVideoKeepsItsMotionAndItsConditions() throws IOException {
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
        Sensor temperature = add(Sensor.TYPE_AMBIENT_TEMPERATURE);
        Sensor gyroscope = add(Sensor.TYPE_GYROSCOPE);
        cameraView.getAmbientSensors().start();
        report(temperature, 30f);
        // Tagged with the quarter turn the old API's recorder tags a 90 degree sensor's with.
        File video = resource("chromium_bear_rotate_90.mp4");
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

        // As the view holds it: what starts the sensors is the view's package's alone.
        ICameraModule module = new LegacyCameraModule(cameraView);
        module.startRecordingMotion();
        module.onRecorderStarted();
        long started = SystemClock.elapsedRealtimeNanos();
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(gyroscope)
                .setTimestamp(started + 10_000_000L).setValues(new float[] {0.5f, 0, 0})
                .build());
        module.showVideoConfirmation(video);
        awaitHandOff(handedOn, 1);

        MediaTags tags = MediaTags.open(video);
        List<MediaTags.MotionSample> motion = tags.getMotionSamples();
        assertEquals(1, motion.size());
        assertEquals(10_000, motion.get(0).getTime(TimeUnit.MICROSECONDS));
        // The device's x is a 90 degree back camera's -y.
        assertEquals(-0.5, motion.get(0).getValues()[1], 1e-6);
        assertNotNull(tags.getAmbientConditions());
        assertEquals(30, tags.getAmbientConditions().getTemperature(), 1e-3);
    }

    @Test
    public void aDeviceWithoutTheSensorsHandsTheCaptureOnUntouchedAtOnce() throws IOException {
        cameraView.getAmbientSensors().start();
        File picture = jpeg();
        byte[] before = Files.readAllBytes(picture.toPath());
        List<AmbientConditions> handedOn = listenForPictures();

        new LegacyCameraModule(cameraView).showImageConfirmation(picture,
                Collections.singletonList(picture));

        ShadowLooper.idleMainLooper();
        assertEquals("handed on without waiting for a thread", 1, handedOn.size());
        assertNull(handedOn.get(0));
        assertTrue(Arrays.equals(before, Files.readAllBytes(picture.toPath())));
    }

    @Test
    @Config(shadows = {ShadowAvailableTextureView.class, ShadowInjectableImageReader.class})
    public void theCameraListensOnlyWhileOpen() {
        Sensor light = add(Sensor.TYPE_LIGHT);
        Shadows.shadowOf((Application) context).grantPermissions(Manifest.permission.CAMERA);
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView.onFinishInflate();
        cameraView.layout(0, 0, 1080, 1920);
        AmbientSensors ambient = cameraView.getAmbientSensors();

        cameraView.open();
        ShadowLooper.idleMainLooper();
        SensorEventListener listener = ambient.getSubscription();
        assertTrue(sensors.hasListener(listener, light));

        cameraView.close();
        ShadowLooper.idleMainLooper();
        Unregistrations.awaitIdleForTesting();
        assertFalse(sensors.hasListener(listener));
    }

    /** The conditions each picture held when it was handed on to the app. */
    private List<AmbientConditions> listenForPictures() {
        List<AmbientConditions> handedOn = new ArrayList<>();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override
            public void onImageConfirmation() {}

            @Override
            public void onImageCaptured(File file) {
                handedOn.add(conditionsOf(file));
            }

            @Override
            public void onFailure() {}
        });
        return handedOn;
    }

    private static AmbientConditions conditionsOf(File file) {
        try {
            return MediaTags.open(file).getAmbientConditions();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** Runs the main looper until the writing thread has handed on as many captures. */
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

    private Sensor add(int type) {
        Sensor sensor = SensorBuilder.newBuilder().setType(type).build();
        sensors.addSensor(sensor);
        return sensor;
    }

    private void report(Sensor sensor, float value) {
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(sensor)
                .setValues(new float[] {value}).build());
    }

    private File jpeg() throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888);
        File file = folder.newFile();
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
        }
        return file;
    }

    private File resource(String name) throws IOException {
        File file = new File(folder.getRoot(), name);
        try (InputStream in = AmbientMetadataTest.class.getResourceAsStream("/media/" + name);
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
