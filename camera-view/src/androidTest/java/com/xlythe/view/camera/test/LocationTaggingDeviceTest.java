package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link CameraView#setLocationTaggingEnabled}, on every backend, while the app holds the
 * location permission and the device knows where it is: a capture is tagged while tagging is on,
 * and carries no location once it is off.
 *
 * <p>The tagged capture first, because a capture without a location proves nothing unless the
 * same camera would have written one.</p>
 */
@RunWith(Parameterized.class)
public final class LocationTaggingDeviceTest {
    private static final String TAG = "LocationTaggingDeviceTest";

    /** How long the camera has to open, and a capture to be reported. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long each recording runs. */
    private static final long RECORD_MILLIS = 2_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    /** Whether this test put a mock provider in place that has to be taken back out. */
    private boolean mInjectedLocation;

    public LocationTaggingDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
        injectTestLocation();
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        if (!mInjectedLocation) {
            return;
        }
        mInjectedLocation = false;
        LocationManager manager = locationManager();
        try {
            manager.removeTestProvider(LocationManager.GPS_PROVIDER);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Nothing to put back if it was never taken.
        }
    }

    /** A picture taken with tagging off has no GPS Exif, though one taken with it on does. */
    @Test
    public void aPictureTakenWithTaggingOffHasNoLocation() throws Exception {
        File tagged = temporaryFile(".jpg");
        File untagged = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            try {
                capture(camera, tagged, false);
                onMain(() -> camera.setLocationTaggingEnabled(false));
                capture(camera, untagged, false);
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        }

        ExifInterface on = new ExifInterface(tagged.getAbsolutePath());
        ExifInterface off = new ExifInterface(untagged.getAbsolutePath());
        Log.i(TAG, backend + " picture with tagging on: " + Arrays.toString(on.getLatLong())
                + ", off: " + Arrays.toString(off.getLatLong()));
        assertNotNull(backend + " tagged no picture, so the one without proves nothing",
                on.getLatLong());
        assertNull(backend + " tagged a picture with tagging off",
                off.getAttribute(ExifInterface.TAG_GPS_LATITUDE));
        assertNull(backend + " tagged a picture with tagging off",
                off.getAttribute(ExifInterface.TAG_GPS_LONGITUDE));
        assertNull(backend + " tagged a picture with tagging off",
                off.getAttribute(ExifInterface.TAG_GPS_ALTITUDE));
    }

    /** A recording made with tagging off has no location, though one made with it on does. */
    @Test
    public void aRecordingMadeWithTaggingOffHasNoLocation() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        File tagged = temporaryFile(".mp4");
        File untagged = temporaryFile(".mp4");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            try {
                capture(camera, tagged, true);
                onMain(() -> camera.setLocationTaggingEnabled(false));
                capture(camera, untagged, true);
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        }

        String on = recordedLocation(tagged);
        String off = recordedLocation(untagged);
        Log.i(TAG, backend + " recording with tagging on: " + on + ", off: " + off);
        assertNotNull(backend + " tagged no recording, so the one without proves nothing", on);
        assertNull(backend + " tagged a recording with tagging off", off);
    }

    /** The ISO 6709 location a recording carries, or null if it carries none. */
    @Nullable
    private String recordedLocation(@NonNull File file) {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(file.getAbsolutePath());
            return reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION);
        } finally {
            try {
                reader.release();
            } catch (Exception ignored) {
                // Declared to throw an IOException from API 29, though there is nothing to undo.
            }
        }
    }

    /** Takes a picture, or records for a while, into a file, failing if it is not a success. */
    private void capture(@NonNull CameraView camera, @NonNull File file, boolean video)
            throws Exception {
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        CameraView.OnCaptureResultListener listener = captured -> {
            result.set(captured);
            reported.countDown();
        };
        if (video) {
            onMain(() -> camera.startRecording(file, listener));
            Thread.sleep(RECORD_MILLIS);
            onMain(camera::stopRecording);
        } else {
            onMain(() -> camera.takePicture(file, listener));
        }
        assertTrue(backend + " never reported the capture",
                reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CaptureResult captured = result.get();
        Assume.assumeFalse(backend + " recorded nothing on this device's encoder",
                video && isEmptyOnAnEmulator(captured));
        if (captured instanceof CaptureResult.Failure) {
            throw new AssertionError(backend + " reported a failure: "
                    + ((CaptureResult.Failure) captured).getError());
        }
        assertTrue(backend + " wrote nothing", file.length() > 0);
    }

    /**
     * Whether an emulator's software encoder gave CameraX nothing to write, which is the
     * encoder's limit rather than the library's, as in BackendMatrixDeviceTest.
     */
    private boolean isEmptyOnAnEmulator(@Nullable CaptureResult result) {
        if (!DeviceState.isEmulator() || backend != CameraView.Backend.CAMERA_X
                || !(result instanceof CaptureResult.Failure)) {
            return false;
        }
        String error = String.valueOf(((CaptureResult.Failure) result).getError());
        return error.contains("error 8") || error.contains("no file");
    }

    /**
     * Pushes a known location onto the GPS provider before the camera opens, so the library has
     * one to tag with, as VideoQualityDeviceTest does.
     */
    private void injectTestLocation() {
        LocationManager manager = locationManager();
        Location where = new Location(LocationManager.GPS_PROVIDER);
        where.setLatitude(37.4219983);
        where.setLongitude(-122.084);
        where.setAltitude(30);
        where.setAccuracy(1f);
        where.setTime(System.currentTimeMillis());
        where.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        try {
            manager.addTestProvider(LocationManager.GPS_PROVIDER,
                    false /* requiresNetwork */, false /* requiresSatellite */,
                    false /* requiresCell */, false /* hasMonetaryCost */,
                    true /* supportsAltitude */, true /* supportsSpeed */,
                    true /* supportsBearing */,
                    Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            manager.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true);
            manager.setTestProviderLocation(LocationManager.GPS_PROVIDER, where);
            mInjectedLocation = true;
        } catch (SecurityException | IllegalArgumentException denied) {
            Assume.assumeNoException("this device will not accept a mock location; grant it with"
                    + " 'adb shell appops set com.xlythe.view.camera.test"
                    + " android:mock_location allow'", denied);
        }
    }

    @NonNull
    private static LocationManager locationManager() {
        return (LocationManager) ApplicationProvider.getApplicationContext()
                .getSystemService(Context.LOCATION_SERVICE);
    }

    @NonNull
    private static File temporaryFile(@NonNull String suffix) throws Exception {
        File file = File.createTempFile("location", suffix,
                ApplicationProvider.getApplicationContext().getCacheDir());
        file.deleteOnExit();
        return file;
    }

    /** Opens the activity's camera on the backend under test and waits until it is usable. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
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
            if (camera.isOpen()) {
                opened.countDown();
            } else {
                camera.open();
            }
        });
        assertTrue("the " + backend + " backend did not open "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        assertNotNull(camera);
        DeviceState.turnTheFlashOff(camera);
        camera.post(() -> camera.setShutterSoundEnabled(false));
        return camera;
    }
}
