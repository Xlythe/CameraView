package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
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
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Noise reduction, sharpening and a picked stabilization mode, on each backend, through the
 * device's own camera. Each is read back from the last request the camera service sent the
 * camera, which {@code dumpsys media.camera} prints, so what is checked is what the camera got.
 */
@RunWith(Parameterized.class)
public final class ProcessingLevelDeviceTest {
    private static final String TAG = "ProcessingLevelDevice";

    /** How long to wait for the camera or a picture. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** How long a change is given to rebuild the camera's session. */
    private static final long SETTLE_MILLIS = 3_000;

    private static final String NOISE_REDUCTION = "android.noiseReduction.mode";
    private static final String EDGE = "android.edge.mode";
    private static final String VIDEO_STABILIZATION = "android.control.videoStabilizationMode";
    private static final String OPTICAL_STABILIZATION = "android.lens.opticalStabilizationMode";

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

    public ProcessingLevelDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device",
                context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void eachLevelReachesTheCamera() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            Set<CameraView.ProcessingLevel> noiseReductions =
                    read(scenario, CameraView::getSupportedNoiseReductions);
            Set<CameraView.ProcessingLevel> sharpenings =
                    read(scenario, CameraView::getSupportedSharpenings);
            Log.i(TAG, backend + ": noise reduction " + noiseReductions
                    + ", sharpening " + sharpenings);
            if (backend == CameraView.Backend.LEGACY) {
                assertEquals(EnumSet.of(CameraView.ProcessingLevel.AUTO), noiseReductions);
                assertEquals(EnumSet.of(CameraView.ProcessingLevel.AUTO), sharpenings);
                return;
            }
            assertTrue("AUTO is always offered",
                    noiseReductions.contains(CameraView.ProcessingLevel.AUTO));
            for (CameraView.ProcessingLevel level : new CameraView.ProcessingLevel[] {
                    CameraView.ProcessingLevel.OFF, CameraView.ProcessingLevel.HIGH_QUALITY,
                    CameraView.ProcessingLevel.FAST}) {
                boolean noise = noiseReductions.contains(level);
                boolean edge = sharpenings.contains(level);
                if (!noise && !edge) {
                    Log.i(TAG, backend + " " + level + ": not offered");
                    continue;
                }
                scenario.onActivity(activity -> {
                    if (noise) activity.getCameraView().setNoiseReduction(level);
                    if (edge) activity.getCameraView().setSharpening(level);
                });
                settle(scenario);
                String request = lastRequest();
                String noiseSent = value(request, NOISE_REDUCTION);
                String edgeSent = value(request, EDGE);
                Log.i(TAG, String.format(Locale.US, "%s %s: sent noise reduction %s, edge %s",
                        backend, level, noiseSent, edgeSent));
                if (noise) {
                    assertEquals(backend + "'s noise reduction", level.name(), noiseSent);
                }
                if (edge) {
                    assertEquals(backend + "'s sharpening", level.name(), edgeSent);
                }
            }

            // A picture still comes out with processing turned off.
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                if (camera.getSupportedNoiseReductions().contains(CameraView.ProcessingLevel.OFF)) {
                    camera.setNoiseReduction(CameraView.ProcessingLevel.OFF);
                }
                if (camera.getSupportedSharpenings().contains(CameraView.ProcessingLevel.OFF)) {
                    camera.setSharpening(CameraView.ProcessingLevel.OFF);
                }
            });
            settle(scenario);
            File picture = take(scenario);
            Log.i(TAG, backend + ": a picture with processing off, " + picture.length() + " bytes");
            assertTrue(picture.length() > 0);
        }
    }

    @Test
    public void aPickedStabilizationModeReachesTheCamera() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            Set<CameraView.StabilizationMode> modes =
                    read(scenario, CameraView::getSupportedStabilizationModes);
            Log.i(TAG, backend + ": stabilization modes " + modes);
            assertTrue("OFF is always offered", modes.contains(CameraView.StabilizationMode.OFF));
            if (backend == CameraView.Backend.LEGACY) {
                assertEquals(EnumSet.of(CameraView.StabilizationMode.OFF), modes);
                return;
            }
            for (CameraView.StabilizationMode mode : modes) {
                scenario.onActivity(activity -> activity.getCameraView().setStabilizationMode(mode));
                settle(scenario);
                assertEquals(mode, read(scenario, CameraView::getStabilizationMode));
                String request = lastRequest();
                String video = value(request, VIDEO_STABILIZATION);
                String optical = value(request, OPTICAL_STABILIZATION);
                Log.i(TAG, String.format(Locale.US, "%s %s: sent video %s, optical %s",
                        backend, mode, video, optical));
                switch (mode) {
                    case PREVIEW:
                        assertEquals("PREVIEW_STABILIZATION", video);
                        break;
                    case OPTICAL:
                        assertEquals("ON", optical);
                        assertNotEquals("PREVIEW_STABILIZATION", video);
                        assertNotEquals("ON", video);
                        break;
                    case STANDARD:
                        // Steadies a recording, which this preview is not.
                        assertNotEquals("PREVIEW_STABILIZATION", video);
                        break;
                    default:
                        assertEquals("OFF", optical);
                        assertNotEquals("PREVIEW_STABILIZATION", video);
                        assertNotEquals("ON", video);
                        break;
                }
            }
        }
    }

    @NonNull
    private ActivityScenario<CameraTestActivity> open() throws InterruptedException {
        ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setFlash(CameraView.Flash.OFF);
            camera.setShutterSoundEnabled(false);
            camera.setImageConfirmationEnabled(false);
            if (!camera.isOpen()) {
                camera.open();
            }
        });
        assertTrue("the camera did not open on " + backend,
                waitFor(scenario, activity -> activity.getCameraView().isOpen()));
        // The supported sets come from the camera bound, which CameraX publishes after its bind.
        SystemClock.sleep(SETTLE_MILLIS);
        return scenario;
    }

    private void settle(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        SystemClock.sleep(SETTLE_MILLIS);
        assertTrue("the camera did not come back on " + backend,
                waitFor(scenario, activity -> activity.getCameraView().isOpen()));
    }

    /** The settings of the last request the camera service sent a camera, as it prints them. */
    @NonNull
    private static String lastRequest() throws Exception {
        String dump = HdrDeviceEvidence.shell("dumpsys media.camera");
        int start = dump.indexOf("Last request sent");
        assertTrue("the camera service printed no request sent", start >= 0);
        // The settings are indented further than the next section of the device's dump.
        StringBuilder settings = new StringBuilder();
        for (String line : dump.substring(start).split("\n")) {
            if (settings.length() > 0 && line.startsWith("    ") && !line.startsWith("      ")) {
                break;
            }
            settings.append(line).append('\n');
        }
        return settings.toString();
    }

    /**
     * A key's value in a printed request, by its enum name, or null where the request has none.
     * The camera service prints the key and its type on one line, such as "byte[1]", and its
     * value in brackets on the next.
     */
    @Nullable
    private static String value(@NonNull String request, @NonNull String key) {
        int at = request.indexOf(key + " ");
        if (at < 0) {
            return null;
        }
        int open = request.indexOf('[', request.indexOf('\n', at));
        int close = open < 0 ? -1 : request.indexOf(']', open);
        if (close < 0) {
            Log.w(TAG, "no value after " + key + " in\n" + request);
            return null;
        }
        return request.substring(open + 1, close).trim();
    }

    /** Reads something off the view on the main thread. */
    private static <T> T read(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Function<CameraView, T> reader) {
        AtomicReference<T> value = new AtomicReference<>();
        scenario.onActivity(activity -> value.set(reader.apply(activity.getCameraView())));
        return value.get();
    }

    @NonNull
    private File take(@NonNull ActivityScenario<CameraTestActivity> scenario) throws Exception {
        File file = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null),
                "processing-" + backend.name().toLowerCase(Locale.US) + ".jpg");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(File captured) {
                    saved.set(captured);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.takePicture(file);
        });
        assertTrue("the picture never arrived",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull(backend + " failed to take a picture", saved.get());
        return saved.get();
    }

    private static boolean waitFor(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Predicate<CameraTestActivity> condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicReference<Boolean> met = new AtomicReference<>(false);
            scenario.onActivity(activity -> met.set(condition.test(activity)));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
