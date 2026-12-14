package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.app.ActivityOptions;
import android.app.Presentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.display.DisplayManager;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CameraView shown on a second display through {@link Presentation}, as a TV, a monitor or a
 * Miracast sink shows it: the emulator's simulated display, which the platform offers apps as a
 * presentation display. Held either way, the device's rotation turns the camera's frames, never
 * the second display's, which stays at 0. So the preview is shown upright on the TV, and a picture
 * taken from it is upright too: landscape when the device is held in landscape.
 *
 * <p>The display is made with the shell's {@code overlay_display_devices} setting and removed
 * afterwards. The device is turned by the activity's requested orientation, which turns the
 * device's own screen as holding it another way does. Frames shown on the second display are
 * saved in the test app's external files, in presentation-proof, beside the screen of the second
 * display as the shell captures it.</p>
 */
@RunWith(Parameterized.class)
public final class PresentationDeviceTest {
    private static final String TAG = "PresentationDevice";

    /** The simulated second display: a 720p TV at 240 dpi. */
    private static final String OVERLAY_DISPLAY = "1280x720/240";

    /** How long a camera is given to open, and a display to appear. */
    private static final long OPEN_SECONDS = 30;

    /** How long a picture or a recording is given to be saved. */
    private static final long PICTURE_SECONDS = 30;

    /** How long a recording runs. */
    private static final long RECORD_MILLIS = 2_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    /** The presentation on screen, dismissed after each test. */
    @Nullable private Presentation mPresentation;

    public PresentationDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Before
    public void setUp() {
        assumeTrue("the simulated display is an emulator's", DeviceState.isEmulator());
        CameraView.setDefaultBackend(mBackend);
        shell("settings put global overlay_display_devices " + OVERLAY_DISPLAY);
    }

    @After
    public void tearDown() {
        if (mPresentation != null) {
            Presentation presentation = mPresentation;
            mPresentation = null;
            DeviceState.onMain(presentation::dismiss);
        }
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        shell("settings delete global overlay_display_devices");
        // Gone before the next test asks for one, so it never finds this one on its way out.
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (presentationDisplays().length > 0 && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(200);
        }
    }

    @Test
    public void heldUprightThePreviewOnTheTvTurnsByTheDevice() throws Exception {
        assertUprightOnTheTv(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, 0, false, false);
    }

    @Test
    public void heldSidewaysThePreviewOnTheTvTurnsByTheDevice() throws Exception {
        assertUprightOnTheTv(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, 90, false, false);
    }

    @Test
    public void heldTheOtherWayThePreviewOnTheTvTurnsByTheDevice() throws Exception {
        assertUprightOnTheTv(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, 270, false,
                false);
    }

    /**
     * Matching the preview's shape, as a view does unless told otherwise, a picture taken through
     * the TV's landscape view is that landscape shape on every backend, though the device is held
     * upright and its frames stand portrait: the middle of the frame, as the TV showed it.
     */
    @Test
    public void heldUprightAPictureOnTheTvIsTheViewsShape() throws Exception {
        assertUprightOnTheTv(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, 0, true, false);
    }

    /**
     * Matching the preview's shape, a recording through the TV's landscape view while the device
     * is held upright is that landscape shape too, cut from the middle of the frame as a picture
     * is. Below API 21 the old camera API feeds the recorder straight from the camera, so there the
     * recording stays the camera's whole frame, which stands portrait.
     */
    @Test
    public void heldUprightARecordingOnTheTvIsTheViewsShape() throws Exception {
        DeviceState.assumeTheBackendCanRecord(mBackend);
        assertUprightOnTheTv(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, 0, true, true);
    }

    /**
     * Holds the device at a rotation, shows the camera on the TV, and checks that it turns by the
     * device: the rotation it uses, frames on the TV, and the shape of a picture or a recording
     * made there.
     *
     * @param matchView whether pictures and recordings match the view's shape; otherwise they
     *     are the whole frame, whose shape is the device's way round
     * @param record whether to record a video rather than take a picture
     */
    private void assertUprightOnTheTv(int orientation, int degrees, boolean matchView,
            boolean record) throws Exception {
        awaitPresentationDisplay();
        // On the device's own screen: a second display that can host tasks would otherwise be
        // offered the activity, and the device's rotation would never be asked of it.
        Intent intent = new Intent(InstrumentationRegistry.getInstrumentation().getTargetContext(),
                CameraTestActivity.class);
        Bundle options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
                .toBundle();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(intent, options)) {
            // Turning the activity may make it again; the scenario follows the new one.
            scenario.onActivity(activity -> activity.setRequestedOrientation(orientation));
            awaitDeviceRotation(degrees);
            SystemClock.sleep(1_000);
            // Asked for again, as the display can be made again while the device turns.
            Display tv = awaitPresentationDisplay();
            AtomicReference<CameraView> view = new AtomicReference<>();
            CountDownLatch opened = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                // The activity's own camera stays closed, so the TV's has the camera.
                activity.getCameraView().close();
                mPresentation = new Presentation(activity, tv);
                CameraView camera = new CameraView(mPresentation.getContext());
                camera.setMatchPreviewAspectRatio(matchView);
                camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
                    @Override public void onCameraOpened() {
                        opened.countDown();
                    }

                    @Override public void onCameraClosed() {}
                });
                mPresentation.setContentView(camera, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                showOnTheTv(mPresentation);
                view.set(camera);
            });
            CameraView camera = view.get();
            awaitAttached(camera);
            DeviceState.onMain(camera::open);
            assertTrue("the camera opened on the TV", opened.await(OPEN_SECONDS, TimeUnit.SECONDS));

            String label = String.format(Locale.US, "%s-%d%s%s", mBackend, degrees,
                    matchView ? "-view" : "", record ? "-recording" : "");
            int tvRotation = DeviceState.onMain(() -> camera.getDisplay().getRotation());
            int used = DeviceState.onMain(camera::getDisplayRotation);
            int tvId = DeviceState.onMain(() -> camera.getDisplay().getDisplayId());
            Log.i(TAG, label + ": tv display " + tvId + " rotation " + tvRotation
                    + ", camera turned by " + used);
            assertEquals("the view is on the TV", tv.getDisplayId(), tvId);
            assertEquals("the TV itself never turns", Surface.ROTATION_0, tvRotation);
            assertEquals("the frames turn by the device", degrees, used);

            Bitmap frame = awaitFrame(camera);
            save(label + "-tv-frame.png", frame);
            captureTheTv(tvId, label + "-tv-screen.png");

            String made = record ? "recording" : "picture";
            int[] upright = record ? recordVideo(camera, label) : takePicture(camera, label);
            Log.i(TAG, label + ": " + made + " upright " + upright[0] + "x" + upright[1]);
            if (matchView && record && mBackend == CameraView.Backend.LEGACY
                    && Build.VERSION.SDK_INT < 21) {
                assertTrue("the old API's recording is the camera's whole frame, portrait",
                        upright[1] > upright[0]);
            } else if (matchView) {
                int viewWidth = DeviceState.onMain(camera::getWidth);
                int viewHeight = DeviceState.onMain(camera::getHeight);
                assertTrue("the TV's view is landscape", viewWidth > viewHeight);
                assertEquals("the " + made + " is the view's shape",
                        (double) viewWidth / viewHeight, (double) upright[0] / upright[1],
                        0.02 * viewWidth / viewHeight);
            } else if (degrees == 0) {
                assertTrue("held upright, the picture is portrait", upright[1] > upright[0]);
            } else {
                assertTrue("held sideways, the picture is landscape", upright[0] > upright[1]);
            }
            DeviceState.onMain(camera::close);
        }
    }

    /**
     * Shows the presentation, trying again for a few seconds where the window manager hasn't yet
     * made room for a display the display manager already lists.
     */
    private static void showOnTheTv(@NonNull Presentation presentation) {
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        while (true) {
            try {
                presentation.show();
                return;
            } catch (WindowManager.InvalidDisplayException notYet) {
                if (SystemClock.elapsedRealtime() > deadline) {
                    throw notYet;
                }
                SystemClock.sleep(250);
            }
        }
    }

    /** Waits for the simulated display to be offered as a presentation display. */
    @NonNull
    private static Display awaitPresentationDisplay() {
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            Display[] found = presentationDisplays();
            if (found.length > 0 && found[0].isValid()) {
                return found[0];
            }
            SystemClock.sleep(200);
        }
        throw new AssertionError("the simulated display never appeared");
    }

    @NonNull
    private static Display[] presentationDisplays() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        return context.getSystemService(DisplayManager.class)
                .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
    }

    /** Waits for the device's own screen to reach a rotation. */
    private static void awaitDeviceRotation(int degrees) {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Display display = context.getSystemService(DisplayManager.class)
                .getDisplay(Display.DEFAULT_DISPLAY);
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (display.getRotation() * 90 == degrees) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the device never turned to " + degrees);
    }

    private static void awaitAttached(@NonNull CameraView camera) {
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (DeviceState.onMain(() -> camera.isAttachedToWindow() && camera.getWidth() > 0)) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the view never went on the TV");
    }

    /** Waits for the preview to show a picture rather than a blank. */
    @NonNull
    private static Bitmap awaitFrame(@NonNull CameraView camera) {
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        Bitmap last = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            last = DeviceState.onMain(() -> {
                TextureView texture = findTexture(camera);
                return texture == null || !texture.isAvailable() ? null : texture.getBitmap();
            });
            if (last != null && varies(last)) {
                return last;
            }
            SystemClock.sleep(250);
        }
        throw new AssertionError("no frames reached the TV");
    }

    @Nullable
    private static TextureView findTexture(@NonNull View view) {
        if (view instanceof TextureView) {
            return (TextureView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextureView found = findTexture(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** Whether a frame has more than one colour in it, as a camera's does and a blank doesn't. */
    private static boolean varies(@NonNull Bitmap bitmap) {
        int first = bitmap.getPixel(0, 0);
        for (int y = 0; y < bitmap.getHeight(); y += Math.max(1, bitmap.getHeight() / 16)) {
            for (int x = 0; x < bitmap.getWidth(); x += Math.max(1, bitmap.getWidth() / 16)) {
                if (bitmap.getPixel(x, y) != first) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Takes a picture from the camera on the TV, and returns its upright width and height. */
    @NonNull
    private static int[] takePicture(@NonNull CameraView camera, @NonNull String label)
            throws Exception {
        File file = new File(proofDirectory(), label + "-picture.jpg");
        CountDownLatch saved = new CountDownLatch(1);
        AtomicReference<File> result = new AtomicReference<>();
        DeviceState.onMain(() -> {
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(@NonNull File captured) {
                    result.set(captured);
                    saved.countDown();
                }

                @Override public void onFailure() {
                    saved.countDown();
                }
            });
            camera.takePicture(file);
        });
        assertTrue("the picture was saved", saved.await(PICTURE_SECONDS, TimeUnit.SECONDS));
        assertNotNull("the picture did not fail", result.get());
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(result.get().getPath(), bounds);
        int orientation = new ExifInterface(result.get().getPath()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        boolean turned = orientation == ExifInterface.ORIENTATION_ROTATE_90
                || orientation == ExifInterface.ORIENTATION_ROTATE_270
                || orientation == ExifInterface.ORIENTATION_TRANSPOSE
                || orientation == ExifInterface.ORIENTATION_TRANSVERSE;
        return turned ? new int[] {bounds.outHeight, bounds.outWidth}
                : new int[] {bounds.outWidth, bounds.outHeight};
    }

    /**
     * Records a couple of seconds from the camera on the TV, keeps a frame of it beside the
     * pictures, and returns its upright width and height: the size it is stored at, turned by
     * its tag.
     */
    @NonNull
    private static int[] recordVideo(@NonNull CameraView camera, @NonNull String label)
            throws Exception {
        File file = new File(proofDirectory(), label + ".mp4");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> result = new AtomicReference<>();
        DeviceState.onMain(() -> camera.startRecording(file, captured -> {
            if (captured instanceof CaptureResult.Success) {
                result.set(((CaptureResult.Success) captured).getFile());
            }
            finished.countDown();
        }));
        SystemClock.sleep(RECORD_MILLIS);
        DeviceState.onMain(camera::stopRecording);
        assertTrue("the recording finished", finished.await(PICTURE_SECONDS, TimeUnit.SECONDS));
        assertNotNull("the recording did not fail", result.get());
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(result.get().getPath());
            int width = Integer.parseInt(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int height = Integer.parseInt(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rotation = Integer.parseInt(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            Log.i(TAG, label + ": recorded " + width + "x" + height + " turned " + rotation);
            Bitmap frame = retriever.getFrameAtTime(RECORD_MILLIS * 500L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame != null) {
                save(label + "-frame.png", frame);
            }
            return rotation % 180 != 0 ? new int[] {height, width} : new int[] {width, height};
        } finally {
            retriever.release();
        }
    }

    /** Saves what the second display shows, as the shell captures it, beside the frames. */
    private static void captureTheTv(int displayId, @NonNull String name) {
        String path = "/data/local/tmp/presentation-" + displayId + ".png";
        shell("screencap -d " + displayId + " -p " + path);
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(
                uiAutomation().executeShellCommand("cat " + path));
             FileOutputStream out = new FileOutputStream(new File(proofDirectory(), name))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } catch (IOException e) {
            Log.w(TAG, "Could not keep the second display's screen", e);
        }
        shell("rm " + path);
    }

    private static void save(@NonNull String name, @NonNull Bitmap bitmap) {
        try (FileOutputStream out = new FileOutputStream(new File(proofDirectory(), name))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Could not keep " + name, e);
        }
    }

    @NonNull
    private static File proofDirectory() {
        File directory = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), "presentation-proof");
        directory.mkdirs();
        return directory;
    }

    @NonNull
    private static UiAutomation uiAutomation() {
        return InstrumentationRegistry.getInstrumentation().getUiAutomation();
    }

    /** Runs a shell command and waits for it to finish. */
    private static void shell(@NonNull String command) {
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(
                uiAutomation().executeShellCommand(command))) {
            byte[] buffer = new byte[4096];
            while (in.read(buffer) > 0) {
                // Drained, so the command has finished when this returns.
            }
        } catch (IOException e) {
            throw new AssertionError("the shell could not run " + command, e);
        }
    }
}
