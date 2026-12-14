package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowHeldReleaseCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowPausedAsyncTask;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Closing an old-API camera releases it off the main thread, which a phone's camera service takes
 * a few hundred milliseconds to do, and whatever needs the camera gone waits for the release: the
 * next open, the view's texture, and nothing the released camera still reports reaches the app.
 *
 * <p>Releases run on a thread of the test's own here, held until the test lets them go.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class,
        ShadowHeldReleaseCamera.class})
public class LegacyReleaseOffMainThreadTest {
    /** The smallest JPEG the saver takes. */
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};

    /** How long the test waits for a release it has let go. */
    private static final long TIMEOUT_SECONDS = 5;

    /** The view under test, on the old camera API. */
    private CameraView cameraView;

    /** Where cameras are released, in place of the library's own thread. */
    private ExecutorService releaser;

    /** How many times the view has announced the camera open. */
    private final AtomicInteger opened = new AtomicInteger();

    /** How many shutters the app has heard of. */
    private final AtomicInteger shutters = new AtomicInteger();

    /** The picture the app was handed, or null. */
    private final AtomicReference<File> captured = new AtomicReference<>();

    /** How many pictures the app was told failed. */
    private final AtomicInteger failures = new AtomicInteger();

    /** Where a picture goes. */
    private File output;

    @Before
    public void setUp() {
        ShadowHeldReleaseCamera.reset();
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        releaser = Executors.newSingleThreadExecutor();
        LegacyCameraCloser.setReleaser(releaser);

        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
            @Override public void onCameraOpened() {
                opened.incrementAndGet();
            }

            @Override public void onCameraClosed() {}
        });
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onShutter() {
                shutters.incrementAndGet();
            }

            @Override public void onImageConfirmation() {}

            @Override public void onImageCaptured(File file) {
                captured.set(file);
            }

            @Override public void onFailure() {
                failures.incrementAndGet();
            }
        });
        output = new File(context.getCacheDir(), "legacy-release.jpg");
    }

    @After
    public void tearDown() throws Exception {
        ShadowHeldReleaseCamera.letReleasesGo();
        cameraView.close();
        awaitReleases();
        releaser.shutdown();
        LegacyCameraCloser.setReleaser(Runnable::run);
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** close() hands the camera over and returns; the camera goes off the main thread. */
    @Test
    public void closingReleasesTheCameraOffTheMainThread() throws Exception {
        openView();
        Camera camera = currentCamera();
        ShadowHeldReleaseCamera.holdReleases();

        cameraView.close();
        idle();

        assertFalse("released on the main thread",
                ShadowHeldReleaseCamera.wasReleasedOnMain());
        assertFalse("close() returns before the camera service lets the camera go",
                isReleased(camera));

        ShadowHeldReleaseCamera.letReleasesGo();
        awaitReleases();
        assertTrue(isReleased(camera));
    }

    /** An open straight after a close waits for the release, then opens and is announced. */
    @Test
    public void aReopenWaitsForTheRelease() throws Exception {
        openView();
        Camera first = currentCamera();
        ShadowHeldReleaseCamera.holdReleases();

        cameraView.close();
        cameraView.open();
        idle();
        assertNull("nothing opens over a camera still being released", currentCameraOrNull());
        assertFalse(cameraView.isOpen());

        ShadowHeldReleaseCamera.letReleasesGo();
        awaitReleases();

        Camera second = currentCamera();
        assertNotSame(first, second);
        assertTrue(cameraView.isOpen());
        assertEquals("announced once for each open", 2, opened.get());
        assertEquals(Arrays.asList("open 0", "release", "open 0"),
                ShadowHeldReleaseCamera.getEvents());
    }

    /** Closed again while it waits, the view stays closed once the release is done. */
    @Test
    public void aCloseWhileWaitingCancelsTheReopen() throws Exception {
        openView();
        ShadowHeldReleaseCamera.holdReleases();

        cameraView.close();
        cameraView.open();
        idle();
        cameraView.close();
        idle();
        ShadowHeldReleaseCamera.letReleasesGo();
        awaitReleases();

        assertNull(currentCameraOrNull());
        assertFalse(cameraView.isOpen());
        assertEquals(Arrays.asList("open 0", "release"), ShadowHeldReleaseCamera.getEvents());
    }

    /** A lens switch while an open waits for the release still opens, on the new lens. */
    @Test
    public void aLensSwitchWhileWaitingStillOpens() throws Exception {
        openView();
        ShadowHeldReleaseCamera.holdReleases();

        cameraView.close();
        cameraView.open();
        idle();
        cameraView.toggleCamera();
        idle();
        assertNull(currentCameraOrNull());

        ShadowHeldReleaseCamera.letReleasesGo();
        awaitReleases();

        assertNotNull("the switch kept the open", currentCameraOrNull());
        assertTrue(cameraView.isOpen());
        assertEquals(Arrays.asList("open 0", "release", "open 1"),
                ShadowHeldReleaseCamera.getEvents());
    }

    /** The camera draws into the view's texture until it is released, so the texture waits. */
    @Test
    public void theTextureGoesOnceTheCameraIsReleased() throws Exception {
        openView();
        ShadowHeldReleaseCamera.holdReleases();
        cameraView.close();
        idle();

        AtomicBoolean letGo = new AtomicBoolean();
        module().runOnceClosed(() -> letGo.set(true));
        idle();
        assertFalse("not while the camera is still being released", letGo.get());

        ShadowHeldReleaseCamera.letReleasesGo();
        awaitReleases();
        assertTrue(letGo.get());
    }

    /**
     * A picture whose shutter had not fired fails as the camera closes. The camera may still fire
     * it and deliver the picture while it is released; neither reaches the app.
     */
    @Test
    public void aPictureFromACameraBeingReleasedIsDropped() throws Exception {
        ShadowHeldReleaseCamera.holdShutter();
        openView();
        cameraView.takePicture(output);
        idle();
        ShadowHeldReleaseCamera.holdReleases();

        cameraView.close();
        idle();
        assertEquals(1, failures.get());

        ShadowHeldReleaseCamera.fireShutter();
        ShadowHeldReleaseCamera.deliverPicture(JPEG);
        idle();
        ShadowHeldReleaseCamera.letReleasesGo();
        awaitReleases();

        assertEquals("no shutter after the picture failed", 0, shutters.get());
        assertNull(captured.get());
        assertEquals(1, failures.get());
    }

    /** Opens the view, and waits for it to say so. */
    private void openView() {
        cameraView.open();
        idle();
        assertTrue("the camera should be open", cameraView.isOpen());
    }

    /** The module behind the view. */
    private LegacyCameraModule module() {
        return ReflectionHelpers.getField(cameraView, "mCameraModule");
    }

    private Camera currentCamera() {
        Camera camera = currentCameraOrNull();
        assertNotNull("the camera should be open", camera);
        return camera;
    }

    private Camera currentCameraOrNull() {
        return ReflectionHelpers.getField(module(), "mCamera");
    }

    private static boolean isReleased(Camera camera) {
        ShadowCamera shadow = Shadow.extract(camera);
        return shadow.isReleased();
    }

    /**
     * Waits for every release handed over so far, then runs what waited for them, which may hand
     * over more.
     */
    private void awaitReleases() throws InterruptedException {
        for (int round = 0; round < 3; round++) {
            CountDownLatch done = new CountDownLatch(1);
            releaser.execute(done::countDown);
            assertTrue("the releases never finished",
                    done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            idle();
        }
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
