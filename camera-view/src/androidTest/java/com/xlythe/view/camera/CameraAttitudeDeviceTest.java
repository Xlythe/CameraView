package com.xlythe.view.camera;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The way a capture's lens pointed, on a real device and its real sensors, through each backend:
 * a picture and a video record the lens's elevation, and its heading from true north where the
 * device knows where it is, matching what the test works out for itself from gravity and the
 * magnetic field as the capture starts.
 *
 * <p>Only the angles are logged: never the location, which the heading is corrected with.</p>
 */
@RunWith(Parameterized.class)
public final class CameraAttitudeDeviceTest {
    private static final String TAG = "CameraAttitudeTest";
    private static final long TIMEOUT_SECONDS = 30;

    /** How far apart, in degrees, the file and the test's own working may be on a still device. */
    private static final double ELEVATION_TOLERANCE = 2;

    /**
     * How far apart the headings may be: the test and the library read the magnetometer a few
     * readings apart, and its noise moves the heading more than gravity's moves the elevation.
     */
    private static final double HEADING_TOLERANCE = 5;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    /** The test's own reading of gravity and the field, apart from the library's. */
    private final Sensors sensors = new Sensors();

    public CameraAttitudeDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device", context.getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        Assume.assumeTrue("no gravity to point a lens by", sensors.start(context));
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void tearDown() {
        sensors.stop();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aPictureRecordsTheWayItsLensPointed() throws Exception {
        File file = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "attitude-" + backend + ".jpg");
        try {
            double[] expected = capture(file, false);
            check(file, expected, "picture");
        } finally {
            assertTrue(!file.exists() || file.delete());
        }
    }

    @Test
    public void aVideoRecordsTheWayItsLensPointedAsItStarted() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        File file = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "attitude-" + backend + ".mp4");
        try {
            double[] expected = capture(file, true);
            check(file, expected, "video");
        } finally {
            assertTrue(!file.exists() || file.delete());
        }
    }

    /** The file's elevation and heading against the test's own, logged as angles only. */
    private void check(File file, double[] expected, String kind) throws Exception {
        assertTrue(backend + " wrote no " + kind, file.exists() && file.length() > 0);
        MediaTags tags = MediaTags.open(file);
        AmbientConditions conditions = tags.getAmbientConditions();
        double elevation = conditions == null ? Double.NaN
                : conditions.getCameraElevationAngle();
        float heading = tags.getHeading();
        boolean magnetic = tags.isHeadingMagnetic();
        Log.i(TAG, String.format(Locale.US,
                "%s %s %s sdk=%d elevation=%.2f (test %.2f) heading=%.2f%s (test %.2f%s)",
                Build.MODEL, backend, kind, Build.VERSION.SDK_INT, elevation, expected[0],
                heading, magnetic ? "M" : "T", expected[1], expected[2] > 0 ? "M" : "T"));
        assertEquals(backend + " " + kind + "'s elevation", expected[0], elevation,
                ELEVATION_TOLERANCE);
        if (Double.isNaN(expected[1])) {
            assertTrue(backend + " " + kind + " has a heading the test could not work out: "
                    + heading, Float.isNaN(heading));
        } else {
            double apart = Math.abs(((heading - expected[1]) % 360 + 540) % 360 - 180);
            assertTrue(backend + " " + kind + "'s heading " + heading + " against "
                    + expected[1], apart <= HEADING_TOLERANCE);
            assertEquals(backend + " " + kind + "'s heading is from magnetic north",
                    expected[2] > 0, magnetic);
        }
    }

    /**
     * Opens the camera, lets the sensors settle, works out the way the back lens points, and
     * takes a picture or records two seconds of video into the file.
     *
     * @return the elevation, heading and magnetic north (1) or true north (0) the test worked
     *     out as the capture started, the heading NaN where the field cannot be trusted
     */
    private double[] capture(File file, boolean video) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                if (camera.isOpen()) opened.countDown();
                else camera.open();
            });
            assertTrue("the " + backend + " backend did not open",
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            onMain(() -> camera.setFlash(CameraView.Flash.OFF));
            // A moment for the library's sensors to report, as the test's already have.
            Thread.sleep(1_000);
            boolean front = onMain(camera::isUsingFrontFacingCamera);
            int rotation = onMain(camera::getDisplayRotation);
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<File> saved = new AtomicReference<>();
            double[] expected;
            try {
                if (video) {
                    onMain(() -> camera.setOnVideoCapturedListener(
                            new CameraView.OnVideoCapturedListener() {
                                @Override public void onVideoConfirmation() {}

                                @Override public void onVideoCaptured(File f) {
                                    saved.set(f);
                                    finished.countDown();
                                }

                                @Override public void onFailure() {
                                    finished.countDown();
                                }
                            }));
                    expected = sensors.attitude(front, rotation);
                    onMain(() -> camera.startRecording(file));
                    Thread.sleep(2_000);
                    onMain(camera::stopRecording);
                } else {
                    onMain(() -> camera.setOnImageCapturedListener(
                            new CameraView.OnImageCapturedListener() {
                                @Override public void onImageConfirmation() {}

                                @Override public void onImageCaptured(File f) {
                                    saved.set(f);
                                    finished.countDown();
                                }

                                @Override public void onFailure() {
                                    finished.countDown();
                                }
                            }));
                    expected = sensors.attitude(front, rotation);
                    onMain(() -> camera.takePicture(file));
                }
                assertTrue("the " + backend + " capture never reported",
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
            Assume.assumeTrue("the " + backend + " capture failed on this device",
                    saved.get() != null);
            return expected;
        }
    }

    /** Gravity, the field and the location, read by the test itself. */
    private static final class Sensors implements SensorEventListener {
        private SensorManager mManager;
        private final float[] mGravity = new float[3];
        private final float[] mField = new float[3];
        private boolean mHasGravity;
        private boolean mHasField;
        private int mFieldAccuracy;
        private Context mContext;

        boolean start(Context context) {
            mContext = context;
            mManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            // As the library does: gravity where the device has the sensor, and otherwise the
            // accelerometer, which on a still device reads the same.
            Sensor gravity = mManager.getDefaultSensor(Sensor.TYPE_GRAVITY);
            if (gravity == null) {
                gravity = mManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }
            if (gravity == null) {
                return false;
            }
            mManager.registerListener(this, gravity, SensorManager.SENSOR_DELAY_UI);
            Sensor field = mManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
            if (field != null) {
                mManager.registerListener(this, field, SensorManager.SENSOR_DELAY_UI);
            }
            return true;
        }

        void stop() {
            if (mManager != null) {
                mManager.unregisterListener(this);
            }
        }

        /**
         * The lens's elevation, heading and whether that is from magnetic north (1) or true
         * north (0) now: from true north with a location, from magnetic north without one, and
         * NaN without a field the magnetometer trusts. Worked out from first principles rather
         * than through the library: the lens's direction turned into east, north and up.
         */
        synchronized double[] attitude(boolean front, int displayRotation) {
            assertTrue("gravity never reported", mHasGravity);
            double g = Math.sqrt(mGravity[0] * mGravity[0] + mGravity[1] * mGravity[1]
                    + mGravity[2] * mGravity[2]);
            double lensZ = front ? 1 : -1;
            double elevation = Math.toDegrees(Math.asin(lensZ * mGravity[2] / g));
            Location location = location();
            if (!mHasField || mFieldAccuracy < SensorManager.SENSOR_STATUS_ACCURACY_LOW) {
                return new double[] {elevation, Double.NaN, 0};
            }
            double measured = Math.sqrt(mField[0] * mField[0] + mField[1] * mField[1]
                    + mField[2] * mField[2]);
            GeomagneticField earth = location == null ? null : new GeomagneticField(
                    (float) location.getLatitude(), (float) location.getLongitude(),
                    (float) location.getAltitude(), System.currentTimeMillis());
            if (earth != null) {
                double expected = earth.getFieldStrength() / 1000.0;
                if (Math.abs(measured - expected) > 0.5 * expected) {
                    return new double[] {elevation, Double.NaN, 0};
                }
            } else if (measured < 22 * 0.5 || measured > 67 * 1.5) {
                // Nowhere on earth is the field that weak or strong.
                return new double[] {elevation, Double.NaN, 0};
            }
            // East is the field across gravity; north is gravity across east.
            double[] up = {mGravity[0] / g, mGravity[1] / g, mGravity[2] / g};
            double[] east = normalize(cross(new double[] {mField[0], mField[1], mField[2]}, up));
            double[] north = cross(up, east);
            double[] facing = {0, 0, lensZ};
            if (Math.abs(elevation) > 80) {
                double turn = Math.toRadians(displayRotation);
                double sign = elevation < 0 ? 1 : -1;
                facing = new double[] {sign * Math.round(Math.sin(turn)),
                        sign * Math.round(Math.cos(turn)), 0};
            }
            double heading = Math.toDegrees(Math.atan2(dot(facing, east), dot(facing, north)))
                    + (earth == null ? 0 : earth.getDeclination());
            return new double[] {elevation, ((heading % 360) + 360) % 360, earth == null ? 1 : 0};
        }

        /** Where the device is, as the library would find it, or null. Never logged. */
        private Location location() {
            LocationManager manager =
                    (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
            if (manager == null || mContext.checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                return null;
            }
            try {
                Location best = null;
                for (String provider : new String[] {LocationManager.GPS_PROVIDER,
                        LocationManager.NETWORK_PROVIDER}) {
                    Location known = manager.getLastKnownLocation(provider);
                    if (known != null && (best == null || known.getTime() > best.getTime())) {
                        best = known;
                    }
                }
                return best;
            } catch (SecurityException | IllegalArgumentException e) {
                return null;
            }
        }

        @Override
        public synchronized void onSensorChanged(SensorEvent event) {
            if (event.sensor.getType() != Sensor.TYPE_MAGNETIC_FIELD) {
                System.arraycopy(event.values, 0, mGravity, 0, 3);
                mHasGravity = true;
            } else {
                System.arraycopy(event.values, 0, mField, 0, 3);
                mHasField = true;
                mFieldAccuracy = event.accuracy;
            }
        }

        @Override
        public synchronized void onAccuracyChanged(Sensor sensor, int accuracy) {
            if (sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                mFieldAccuracy = accuracy;
            }
        }

        private static double[] cross(double[] a, double[] b) {
            return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2],
                    a[0] * b[1] - a[1] * b[0]};
        }

        private static double[] normalize(double[] a) {
            double length = Math.sqrt(dot(a, a));
            return new double[] {a[0] / length, a[1] / length, a[2] / length};
        }

        private static double dot(double[] a, double[] b) {
            return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        }
    }

    @NonNull
    @Override
    public String toString() {
        return backend + " on " + Build.MODEL;
    }
}
