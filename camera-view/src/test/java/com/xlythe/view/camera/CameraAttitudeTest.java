package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.Camera;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.location.Location;
import android.location.LocationManager;

import androidx.exifinterface.media.ExifInterface;

import com.xlythe.view.camera.legacy.LegacyCameraModule;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.v2.Camera2Module;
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
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.SensorEventBuilder;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowCameraManager;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSensorManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The way a capture's lens pointed: its elevation from gravity, its heading from the magnetic
 * field turned to true north, and both written into pictures and videos as they are handed on.
 *
 * <p>The device is posed in the world (east, north, up) and gravity and the field are given along
 * its own axes, as its sensors would read them, with the field the earth has at the fake
 * location, so the heading is checked against a lens pointed a known way.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class CameraAttitudeTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    /** How close an angle must come, in degrees. */
    private static final double DEGREES = 0.05;

    private Context context;
    private ShadowSensorManager sensors;
    private CameraView cameraView;
    private CameraAttitude attitude;
    private Location location;
    private GeomagneticField earth;
    private float declination;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        sensors = Shadows.shadowOf(
                (SensorManager) context.getSystemService(Context.SENSOR_SERVICE));
        cameraView = new CameraView(context);
        attitude = cameraView.getCameraAttitude();
        location = FakeLocation.fix(LocationManager.GPS_PROVIDER, FakeLocation.LATITUDE,
                FakeLocation.LONGITUDE, 5);
        earth = new GeomagneticField((float) FakeLocation.LATITUDE,
                (float) FakeLocation.LONGITUDE, 0, System.currentTimeMillis());
        declination = earth.getDeclination();
        // The old API's module asks its camera which way it faces.
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
    }

    @After
    public void tearDown() {
        attitude.stop();
        cameraView.getAmbientSensors().stop();
        ShadowCamera.clearCameraInfo();
        Unregistrations.setExecutor(null);
    }

    @Test
    public void aLevelBackLensFacingMagneticNorthHeadsAtTheDeclination() {
        assertTrue("magnetic north is well east of true north here: " + declination,
                declination > 11 && declination < 15);

        CameraAttitude.Reading reading = pose(0, 0, 0, false, 0);

        assertEquals(0, reading.elevation, DEGREES);
        assertEquals(declination, reading.heading, DEGREES);
    }

    @Test
    public void theHeadingFollowsTheLensRoundTheCompass() {
        assertEquals(90 + declination, pose(90, 0, 0, false, 0).heading, DEGREES);
        assertEquals(200 + declination, pose(200, 0, 0, false, 0).heading, DEGREES);
        // Just west of magnetic north is just east of true north here, and never negative.
        assertEquals(declination - 5, pose(-5, 0, 0, false, 0).heading, DEGREES);
        assertEquals(355 + declination - 360, pose(355, 0, 0, false, 0).heading, DEGREES);
    }

    @Test
    public void turningTheDeviceAboutItsLensChangesNeither() {
        for (int roll : new int[] {90, 180, 270, 33}) {
            CameraAttitude.Reading reading = pose(60, 20, roll, false, 0);
            assertEquals("roll " + roll, 20, reading.elevation, DEGREES);
            assertEquals("roll " + roll, 60 + declination, reading.heading, DEGREES);
        }
    }

    @Test
    public void theElevationIsHowFarAboveTheHorizonTheLensPoints() {
        assertEquals(30, pose(10, 30, 0, false, 0).elevation, DEGREES);
        assertEquals(-45, pose(10, -45, 0, false, 0).elevation, DEGREES);
        assertEquals(10 + declination, pose(10, -45, 0, false, 0).heading, DEGREES);
        assertEquals(79, pose(10, 79, 0, false, 0).elevation, DEGREES);
        assertEquals("still the lens's own heading short of the vertical",
                10 + declination, pose(10, 79, 0, false, 0).heading, DEGREES);
    }

    @Test
    public void theFrontLensLooksTheOtherWay() {
        CameraAttitude.Reading reading = pose(0, 20, 0, true, 0);

        assertEquals(-20, reading.elevation, DEGREES);
        assertEquals(180 + declination, reading.heading, DEGREES);
    }

    @Test
    public void aLensPointingStraightDownTakesItsHeadingFromThePicturesTop() {
        // Flat on its back with its top edge to magnetic north: the back lens looks at the
        // ground, and the top of the picture points wherever the screen's content has it.
        for (int rotation : new int[] {0, 90, 180, 270}) {
            CameraAttitude.Reading reading = pose(0, -90, 0, false, rotation);
            assertEquals(-90, reading.elevation, DEGREES);
            assertEquals("rotation " + rotation, (rotation + declination) % 360,
                    reading.heading, DEGREES);
        }
    }

    @Test
    public void aLensPointingStraightUpTakesItsHeadingFromThePicturesBottom() {
        // Raised overhead from facing magnetic north, face down: the top edge points south, so
        // the bottom of the picture points the way the photographer faces.
        CameraAttitude.Reading reading = pose(0, 90, 0, false, 0);
        assertEquals(90, reading.elevation, DEGREES);
        assertEquals(declination, reading.heading, DEGREES);
        // Its right edge to the east is the top of a picture turned a quarter, whose bottom
        // points west.
        assertEquals(270 + declination, pose(0, 90, 0, false, 90).heading, DEGREES);
    }

    @Test
    public void theHeadingDoesNotJumpAsAnUprightLensTipsIntoTheSteep() {
        for (int pitch : new int[] {-89, -81, -79, 79, 81, 89}) {
            assertEquals("pitch " + pitch, 30 + declination,
                    pose(30, pitch, 0, false, 0).heading, 0.01);
        }
    }

    /**
     * Without a location there is nothing to turn the compass to true north by, so the heading
     * is the compass's own, from magnetic north, and says so.
     */
    @Test
    public void withoutALocationTheHeadingIsFromMagneticNorth() {
        CameraAttitude.Reading reading = CameraAttitude.attitude(gravity(30, 30, 0),
                field(30, 30, 0), false, 0, null, System.currentTimeMillis());

        assertEquals(30, reading.elevation, DEGREES);
        assertEquals(30, reading.heading, DEGREES);
        assertTrue(reading.magnetic);

        CameraAttitude.Reading turned = CameraAttitude.attitude(gravity(250, 0, 0),
                field(250, 0, 0), false, 0, null, System.currentTimeMillis());
        assertEquals(250, turned.heading, DEGREES);
        assertTrue(turned.magnetic);
    }

    /** With a location, the heading is from true north, and isn't marked magnetic. */
    @Test
    public void withALocationTheHeadingIsFromTrueNorth() {
        CameraAttitude.Reading reading = CameraAttitude.attitude(gravity(30, 30, 0),
                field(30, 30, 0), false, 0, location, System.currentTimeMillis());
        assertEquals(30 + declination, reading.heading, DEGREES);
        assertFalse(reading.magnetic);
    }

    /**
     * Without a location, a field is still checked against the earth's, as anywhere on it might
     * be, so a magnet or a shield still gives no heading; one with no field gives none at all.
     */
    @Test
    public void withoutALocationAFieldFarFromAnyOfTheEarthsGivesNoHeading() {
        float[] magnet = scaled(field(0, 0, 0), 4);
        float[] shielded = scaled(field(0, 0, 0), 0.2f);
        for (float[] off : new float[][] {magnet, shielded}) {
            CameraAttitude.Reading reading = CameraAttitude.attitude(gravity(0, 0, 0), off,
                    false, 0, null, System.currentTimeMillis());
            assertTrue(Float.isNaN(reading.heading));
            assertFalse(reading.magnetic);
        }
        CameraAttitude.Reading unreliable = CameraAttitude.attitude(gravity(0, 0, 0), null,
                false, 0, null, System.currentTimeMillis());
        assertTrue(Float.isNaN(unreliable.heading));
        assertFalse(unreliable.magnetic);
    }

    @Test
    public void aFieldFarFromTheEarthsGivesNoHeading() {
        float[] magnet = scaled(field(0, 0, 0), 4);
        float[] shielded = scaled(field(0, 0, 0), 0.2f);
        float[] slightlyOff = scaled(field(0, 0, 0), 1.3f);

        assertTrue(Float.isNaN(headingWith(magnet)));
        assertTrue(Float.isNaN(headingWith(shielded)));
        assertEquals("within half the earth's field it still points north",
                declination, headingWith(slightlyOff), DEGREES);
    }

    @Test
    public void gravityThatSaysNothingOfDownGivesNoReading() {
        assertNull("falling", CameraAttitude.attitude(new float[] {0, 0.2f, 0.1f},
                field(0, 0, 0), false, 0, location, System.currentTimeMillis()));
        assertNull("thrown", CameraAttitude.attitude(new float[] {0, 25, 0},
                field(0, 0, 0), false, 0, location, System.currentTimeMillis()));
    }

    @Test
    public void theSensorsAreReadAsTheyReport() {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor magnetometer = add(Sensor.TYPE_MAGNETIC_FIELD);
        attitude.start();
        assertTrue(sensors.hasListener(attitude.getSubscription(), gravity));
        assertTrue(sensors.hasListener(attitude.getSubscription(), magnetometer));
        assertNull("nothing until gravity reports", attitude.read(false, 0, location));

        report(gravity, gravity(45, 15, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(45, 15, 0), SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM);
        CameraAttitude.Reading reading = attitude.read(false, 0, location);

        assertEquals(15, reading.elevation, DEGREES);
        assertEquals(45 + declination, reading.heading, DEGREES);

        report(gravity, gravity(45, -10, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        assertEquals("the latest wins", -10, attitude.read(false, 0, location).elevation,
                DEGREES);
    }

    @Test
    public void anUnreliableMagnetometerGivesNoHeadingUntilItSettles() {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor magnetometer = add(Sensor.TYPE_MAGNETIC_FIELD);
        attitude.start();
        report(gravity, gravity(0, 0, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(0, 0, 0), SensorManager.SENSOR_STATUS_UNRELIABLE);

        CameraAttitude.Reading reading = attitude.read(false, 0, location);
        assertEquals(0, reading.elevation, DEGREES);
        assertTrue(Float.isNaN(reading.heading));

        attitude.onAccuracyChanged(magnetometer, SensorManager.SENSOR_STATUS_ACCURACY_LOW);
        assertEquals(declination, attitude.read(false, 0, location).heading, DEGREES);
    }

    @Test
    public void anAccelerometerStandsInForAMissingGravitySensor() {
        Sensor accelerometer = add(Sensor.TYPE_ACCELEROMETER);
        attitude.start();
        assertTrue(sensors.hasListener(attitude.getSubscription(), accelerometer));

        // A shake on top of gravity is smoothed away over the readings that follow.
        report(accelerometer, new float[] {6, 12, 3}, SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        for (int i = 0; i < 60; i++) {
            report(accelerometer, gravity(0, 25, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        }
        CameraAttitude.Reading reading = attitude.read(false, 0, location);

        assertEquals(25, reading.elevation, 0.01);
        assertTrue("no magnetometer, no heading", Float.isNaN(reading.heading));
    }

    @Test
    public void aStopUnregistersForgetsAndDropsAQueuedReading() {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        attitude.start();
        report(gravity, gravity(0, 0, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        assertNotNull(attitude.read(false, 0, location));
        SensorEventListener listener = attitude.getSubscription();

        attitude.stop();
        Unregistrations.awaitIdleForTesting();
        assertFalse(sensors.hasListener(listener));
        assertNull(attitude.read(false, 0, location));

        attitude.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(gravity)
                .setValues(gravity(0, 0, 0)).build());
        assertNull("a reading queued before the stop", attitude.read(false, 0, location));
    }

    /**
     * Letting the sensors go runs off the thread that stops them, which closes the camera on the
     * main thread, and a reading the sensor service delivers before it has let go is dropped.
     * Started again meanwhile, the sensors are listened to by a new listener, which the old one's
     * unregistration leaves alone.
     */
    @Test
    public void aStopLetsTheSensorsGoOffTheCallersThread() {
        List<Runnable> unregistrations = new ArrayList<>();
        Unregistrations.setExecutor(unregistrations::add);
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        attitude.start();
        SensorEventListener old = attitude.getSubscription();

        attitude.stop();
        assertTrue("let go on the caller's thread", sensors.hasListener(old, gravity));
        report(gravity, gravity(0, 0, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        assertNull("a reading delivered after the stop", attitude.read(false, 0, location));

        attitude.start();
        runAll(unregistrations);
        assertFalse(sensors.hasListener(old));
        assertTrue(sensors.hasListener(attitude.getSubscription(), gravity));
        report(gravity, gravity(0, 20, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        assertEquals(20, attitude.read(false, 0, location).elevation, DEGREES);
    }

    @Test
    public void aDeviceWithoutTheSensorsReadsNothing() {
        attitude.start();
        assertNull(attitude.read(false, 0, location));
    }

    @Test
    public void aPictureRecordsTheWayItsLensPointedAsItWasTaken() throws IOException {
        givenLocation();
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor magnetometer = add(Sensor.TYPE_MAGNETIC_FIELD);
        attitude.start();
        report(gravity, gravity(120, 12, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(120, 12, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        File picture = jpeg();
        List<MediaTags> handedOn = listenForPictures();
        ICameraModule module = new LegacyCameraModule(cameraView);

        module.noteCaptureStarting(picture);
        // The device is lowered once the shutter has fired, before the picture is handed on.
        report(gravity, gravity(120, -70, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(120, -70, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        module.showImageConfirmation(picture);
        awaitHandOff(handedOn, 1);

        MediaTags tags = handedOn.get(0);
        assertEquals(12, tags.getAmbientConditions().getCameraElevationAngle(), 0.01);
        assertEquals(120 + declination, tags.getHeading(), 0.01);
        assertFalse("from true north", tags.isHeadingMagnetic());
        assertNotNull("Exif's own elevation",
                tags.getExifTag(ExifTags.TAG_CAMERA_ELEVATION_ANGLE));
        ExifInterface exif = new ExifInterface(picture.getPath());
        assertEquals("true north", "T",
                exif.getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF));
        assertEquals((120 + declination) % 360,
                exif.getAttributeDouble(ExifInterface.TAG_GPS_IMG_DIRECTION, -1), 0.01);
    }

    /**
     * With no location, a picture still records which way its lens faced, from magnetic north,
     * as Exif's GPSImgDirectionRef "M", which MediaTags reads back as magnetic.
     */
    @Test
    public void aPictureTakenWithoutALocationRecordsAMagneticHeading() throws IOException {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor magnetometer = add(Sensor.TYPE_MAGNETIC_FIELD);
        attitude.start();
        report(gravity, gravity(200, 5, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(200, 5, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        File picture = jpeg();
        List<MediaTags> handedOn = listenForPictures();
        ICameraModule module = new LegacyCameraModule(cameraView);

        module.noteCaptureStarting(picture);
        module.showImageConfirmation(picture);
        awaitHandOff(handedOn, 1);

        MediaTags tags = handedOn.get(0);
        assertEquals(200, tags.getHeading(), 0.01);
        assertTrue(tags.isHeadingMagnetic());
        ExifInterface exif = new ExifInterface(picture.getPath());
        assertEquals("magnetic north", "M",
                exif.getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF));
        assertEquals(200, exif.getAttributeDouble(ExifInterface.TAG_GPS_IMG_DIRECTION, -1),
                0.01);
    }

    /** A video taken with no location records a magnetic heading, as QuickTime's "M". */
    @Test
    public void aVideoTakenWithoutALocationRecordsAMagneticHeading() throws IOException {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor magnetometer = add(Sensor.TYPE_MAGNETIC_FIELD);
        attitude.start();
        report(gravity, gravity(275, -8, 90), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(275, -8, 90), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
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
        ICameraModule module = new LegacyCameraModule(cameraView);

        module.noteCaptureStarting(video);
        module.showVideoConfirmation(video);
        awaitHandOff(handedOn, 1);

        MediaTags tags = MediaTags.open(video);
        assertEquals(275, tags.getHeading(), 0.01);
        assertTrue(tags.isHeadingMagnetic());
        assertEquals("+275.00M", VideoMetadata.read(video, VideoMetadata.Tag.DIRECTION_FACING));
    }

    @Test
    public void aPictureNotStartedThroughTheViewRecordsTheWayItPointsWhenHandedOn()
            throws IOException {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        attitude.start();
        report(gravity, gravity(0, -30, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        File picture = jpeg();
        List<MediaTags> handedOn = listenForPictures();

        new LegacyCameraModule(cameraView).showImageConfirmation(picture);
        awaitHandOff(handedOn, 1);

        MediaTags tags = handedOn.get(0);
        assertEquals(-30, tags.getAmbientConditions().getCameraElevationAngle(), 0.01);
        assertTrue("no magnetometer, so no heading", Float.isNaN(tags.getHeading()));
    }

    @Test
    public void theElevationJoinsTheAmbientConditions() throws IOException {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor light = add(Sensor.TYPE_LIGHT);
        attitude.start();
        cameraView.getAmbientSensors().start();
        report(gravity, gravity(0, 5, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(light)
                .setValues(new float[] {320}).build());
        File picture = jpeg();
        List<MediaTags> handedOn = listenForPictures();

        new LegacyCameraModule(cameraView).showImageConfirmation(picture);
        awaitHandOff(handedOn, 1);

        AmbientConditions conditions = handedOn.get(0).getAmbientConditions();
        assertEquals(5, conditions.getCameraElevationAngle(), 0.01);
        assertEquals(320, conditions.getIlluminance(), 1e-3);
    }

    @Test
    public void aVideoRecordsTheWayItsLensPointedAsItStarted() throws IOException {
        givenLocation();
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor magnetometer = add(Sensor.TYPE_MAGNETIC_FIELD);
        attitude.start();
        report(gravity, gravity(275, -8, 90), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(275, -8, 90), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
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
        ICameraModule module = new LegacyCameraModule(cameraView);

        module.noteCaptureStarting(video);
        report(gravity, gravity(10, 40, 90), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        report(magnetometer, field(10, 40, 90), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        module.showVideoConfirmation(video);
        awaitHandOff(handedOn, 1);

        MediaTags tags = MediaTags.open(video);
        float expected = (float) ((275 + declination) % 360);
        assertEquals(expected, tags.getHeading(), 0.01);
        // Hundredths of a degree from true north. The heading is measured, so the last digit can
        // round either way where the declination puts it on a half.
        String facing = VideoMetadata.read(video, VideoMetadata.Tag.DIRECTION_FACING);
        assertTrue("written as QuickTime's true heading: " + facing,
                facing != null && facing.matches("\\+\\d{3}\\.\\d{2}T"));
        assertEquals(expected, Float.parseFloat(facing.substring(1, facing.length() - 1)), 0.01);
        assertEquals(-8, tags.getAmbientConditions().getCameraElevationAngle(), 0.01);
    }

    @Test
    public void aCaptureWithNothingToRecordIsHandedOnUntouchedAtOnce() throws IOException {
        attitude.start();
        File picture = jpeg();
        byte[] before = Files.readAllBytes(picture.toPath());
        List<MediaTags> handedOn = listenForPictures();
        ICameraModule module = new LegacyCameraModule(cameraView);

        module.noteCaptureStarting(picture);
        module.showImageConfirmation(picture);

        ShadowLooper.idleMainLooper();
        assertEquals("handed on without waiting for a thread", 1, handedOn.size());
        assertTrue(Arrays.equals(before, Files.readAllBytes(picture.toPath())));
    }

    @Test
    public void onlyTheLatestCapturesAttitudesAreKept() throws IOException {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        attitude.start();
        report(gravity, gravity(0, 50, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        ICameraModule module = new LegacyCameraModule(cameraView);
        File first = jpeg();
        module.noteCaptureStarting(first);
        // Sixteen captures that never finish start after it, and push it out.
        for (int i = 0; i < 16; i++) {
            module.noteCaptureStarting(folder.newFile());
        }
        report(gravity, gravity(0, -50, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);
        List<MediaTags> handedOn = listenForPictures();

        module.showImageConfirmation(first);
        awaitHandOff(handedOn, 1);

        assertEquals("read afresh as it is handed on", -50,
                handedOn.get(0).getAmbientConditions().getCameraElevationAngle(), 0.01);
    }

    @Test
    @Config(shadows = {ShadowAvailableTextureView.class, ShadowInjectableImageReader.class})
    public void theCameraListensOnlyWhileOpen() {
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        Sensor magnetometer = add(Sensor.TYPE_MAGNETIC_FIELD);
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(android.Manifest.permission.CAMERA);
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView.onFinishInflate();
        cameraView.layout(0, 0, 1080, 1920);

        cameraView.open();
        ShadowLooper.idleMainLooper();
        SensorEventListener listener = attitude.getSubscription();
        assertTrue(sensors.hasListener(listener, gravity));
        assertTrue(sensors.hasListener(listener, magnetometer));

        cameraView.close();
        ShadowLooper.idleMainLooper();
        Unregistrations.awaitIdleForTesting();
        assertFalse(sensors.hasListener(listener));
    }

    @Test
    public void aCameraPluggedInRecordsNoAttitude() {
        ShadowCameraManager cameras = Shadow.extract(context.getSystemService(CameraManager.class));
        cameras.addCamera("7", FakeCamera2.characteristics(CameraMetadata.LENS_FACING_EXTERNAL,
                0, CameraMetadata.INFO_DEVICE_TYPE_EXTERNAL, false,
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL,
                FakeCamera2.RawSupport.NONE));
        Sensor gravity = add(Sensor.TYPE_GRAVITY);
        attitude.start();
        report(gravity, gravity(0, 0, 0), SensorManager.SENSOR_STATUS_ACCURACY_HIGH);

        ICameraModule external = new Camera2Module(cameraView);
        assertFalse(external.isLensInDevice());

        FakeCamera2.setCharacteristic(context, "7", CameraCharacteristics.LENS_FACING,
                CameraMetadata.LENS_FACING_BACK);
        ICameraModule builtIn = new Camera2Module(cameraView);
        assertTrue(builtIn.isLensInDevice());
    }

    /**
     * Poses the device, reads its sensors as they would report, and returns the way the lens
     * points, with the fake location.
     *
     * @param yaw where the back lens faces, in degrees clockwise from magnetic north
     * @param pitch how far above the horizon the back lens points, in degrees
     * @param roll how far the device is turned clockwise about its back lens, in degrees
     */
    private CameraAttitude.Reading pose(double yaw, double pitch, double roll, boolean front,
            int displayRotation) {
        CameraAttitude.Reading reading = CameraAttitude.attitude(gravity(yaw, pitch, roll),
                field(yaw, pitch, roll), front, displayRotation, location,
                System.currentTimeMillis());
        assertNotNull(reading);
        return reading;
    }

    private float headingWith(float[] field) {
        return CameraAttitude.attitude(gravity(0, 0, 0), field, false, 0, location,
                System.currentTimeMillis()).heading;
    }

    /** Gravity along the posed device's axes, as a gravity sensor reports it: pointing up. */
    private static float[] gravity(double yaw, double pitch, double roll) {
        return alongDevice(new double[] {0, 0, SensorManager.STANDARD_GRAVITY}, yaw, pitch, roll);
    }

    /** The earth's field at the fake location along the posed device's axes, in microtesla. */
    private float[] field(double yaw, double pitch, double roll) {
        // North and down in nanotesla, with magnetic north as the posing's north.
        double horizontal = earth.getHorizontalStrength() / 1000.0;
        double down = earth.getZ() / 1000.0;
        return alongDevice(new double[] {0, horizontal, -down}, yaw, pitch, roll);
    }

    /**
     * A vector in the world, east, north and up, along the axes of a device whose back lens faces
     * the yaw and pitch, turned clockwise about the lens by the roll. With no roll, the device's
     * top edge is as near up as the lens allows; flat on its back, it points to the yaw.
     */
    private static float[] alongDevice(double[] world, double yaw, double pitch, double roll) {
        double y = Math.toRadians(yaw);
        double p = Math.toRadians(pitch);
        double[] lens = {Math.sin(y) * Math.cos(p), Math.cos(y) * Math.cos(p), Math.sin(p)};
        double[] z = {-lens[0], -lens[1], -lens[2]};
        double[] top = {-Math.sin(y) * Math.sin(p), -Math.cos(y) * Math.sin(p), Math.cos(p)};
        double[] right = cross(top, z);
        // Turning the device clockwise, as its user sees it, moves its top edge to the right.
        double r = Math.toRadians(roll);
        double[] x = add(scale(right, Math.cos(r)), scale(top, -Math.sin(r)));
        double[] yAxis = add(scale(right, Math.sin(r)), scale(top, Math.cos(r)));
        return new float[] {(float) dot(world, x), (float) dot(world, yAxis),
                (float) dot(world, z)};
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2],
                a[0] * b[1] - a[1] * b[0]};
    }

    private static double[] scale(double[] a, double s) {
        return new double[] {a[0] * s, a[1] * s, a[2] * s};
    }

    private static double[] add(double[] a, double[] b) {
        return new double[] {a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static float[] scaled(float[] vector, float by) {
        return new float[] {vector[0] * by, vector[1] * by, vector[2] * by};
    }

    private void givenLocation() {
        FakeLocation.addProviders(context);
        FakeLocation.grantFine(context);
        FakeLocation.setLastKnown(context, LocationManager.GPS_PROVIDER, location);
    }

    /** Runs the unregistrations held back so far, in the order asked. */
    private static void runAll(List<Runnable> unregistrations) {
        while (!unregistrations.isEmpty()) {
            unregistrations.remove(0).run();
        }
    }

    private Sensor add(int type) {
        Sensor sensor = SensorBuilder.newBuilder().setType(type).build();
        sensors.addSensor(sensor);
        return sensor;
    }

    private void report(Sensor sensor, float[] values, int accuracy) {
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(sensor)
                .setValues(values).setAccuracy(accuracy).build());
    }

    /** Each picture's tags as it was handed on to the app. */
    private List<MediaTags> listenForPictures() {
        List<MediaTags> handedOn = new ArrayList<>();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override
            public void onImageConfirmation() {}

            @Override
            public void onImageCaptured(File file) {
                try {
                    handedOn.add(MediaTags.open(file));
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            }

            @Override
            public void onFailure() {}
        });
        return handedOn;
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
        try (InputStream in = CameraAttitudeTest.class.getResourceAsStream("/media/" + name);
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
