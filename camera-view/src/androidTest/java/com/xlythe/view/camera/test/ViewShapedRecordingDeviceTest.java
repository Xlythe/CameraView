package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;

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
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording through a 20:9 view, the shape a full-screen view takes on a tall phone, is the
 * view's shape: the middle of the camera's frame, as CameraX's view port cuts it, wherever the
 * recording is drawn. The old camera API feeds the recorder straight from the camera, so there
 * the camera has to write that shape: the recording is the view's shape where the camera lists a
 * size of it to record at, as tall phones' cameras do, and the camera's whole frame elsewhere.
 *
 * <p>A frame of each recording is kept in the test app's external files, in
 * recording-crop-proof, to show that each backend keeps the same part of the scene.</p>
 */
@RunWith(Parameterized.class)
public final class ViewShapedRecordingDeviceTest {
    private static final String TAG = "ViewShapedRecording";

    /** How long a camera is given to open, and a recording to be saved. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long the recording runs. */
    private static final long RECORD_MILLIS = 2_000;

    /** The view's upright width, in parts of its 20:9 shape. */
    private static final int VIEW_WIDTH = 9;

    /** The view's upright height, in the same parts. */
    private static final int VIEW_HEIGHT = 20;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    /**
     * The sizes the old API's back camera lists for recording, read before a view opens it; null
     * for the other backends, or where the camera lists none.
     */
    @Nullable private List<Camera.Size> mLegacyVideoSizes;

    /** The old API's back camera's id, or -1 where there is none. */
    private int mLegacyCamera = -1;

    /** That camera's sensor orientation. */
    private int mLegacySensorOrientation;

    public ViewShapedRecordingDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Before
    public void setUp() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(mBackend);
        CameraView.setDefaultBackend(mBackend);
        if (mBackend == CameraView.Backend.LEGACY) {
            readTheLegacyCamerasSizes();
        }
    }

    /** Reads what the old API's back camera lists for recording, while no view holds it. */
    private void readTheLegacyCamerasSizes() {
        for (int id = 0; id < Camera.getNumberOfCameras(); id++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(id, info);
            if (info.facing != Camera.CameraInfo.CAMERA_FACING_BACK) {
                continue;
            }
            Camera camera = Camera.open(id);
            try {
                mLegacyVideoSizes = camera.getParameters().getSupportedVideoSizes();
            } finally {
                camera.release();
            }
            mLegacyCamera = id;
            mLegacySensorOrientation = info.orientation;
            return;
        }
    }

    /**
     * Whether the old API's back camera records the upright view's shape, by the rule the library
     * documents for a HIGH recording: the profile it records at has that shape, or the camera
     * lists a size of it to record at, in the shape the camera sees the view in, at that
     * profile's resolution (no more lines than it, more than the next profile down) and within
     * the camera's largest profile.
     */
    private boolean legacyCameraRecordsTheShape(int viewWidth, int viewHeight) {
        if (mLegacyCamera < 0) {
            return false;
        }
        float shape = mLegacySensorOrientation % 180 != 0
                ? (float) viewHeight / viewWidth : (float) viewWidth / viewHeight;
        CamcorderProfile profile = null;
        for (int quality : new int[] {CamcorderProfile.QUALITY_1080P,
                CamcorderProfile.QUALITY_720P, CamcorderProfile.QUALITY_480P}) {
            if (CamcorderProfile.hasProfile(mLegacyCamera, quality)) {
                profile = CamcorderProfile.get(mLegacyCamera, quality);
                break;
            }
        }
        if (profile == null) {
            profile = CamcorderProfile.get(mLegacyCamera, CamcorderProfile.QUALITY_LOW);
        }
        if (Math.abs((float) profile.videoFrameWidth / profile.videoFrameHeight - shape) < 0.01f) {
            return true;
        }
        if (mLegacyVideoSizes == null) {
            return false;
        }
        int lines = Math.min(profile.videoFrameWidth, profile.videoFrameHeight);
        int longest = Math.max(profile.videoFrameWidth, profile.videoFrameHeight);
        int fewerLines = 0;
        for (int quality : new int[] {CamcorderProfile.QUALITY_HIGH,
                CamcorderProfile.QUALITY_1080P, CamcorderProfile.QUALITY_720P,
                CamcorderProfile.QUALITY_480P, CamcorderProfile.QUALITY_LOW}) {
            if (!CamcorderProfile.hasProfile(mLegacyCamera, quality)) {
                continue;
            }
            CamcorderProfile other = CamcorderProfile.get(mLegacyCamera, quality);
            int otherLines = Math.min(other.videoFrameWidth, other.videoFrameHeight);
            longest = Math.max(longest, Math.max(other.videoFrameWidth, other.videoFrameHeight));
            if (otherLines < lines) {
                fewerLines = Math.max(fewerLines, otherLines);
            }
        }
        for (Camera.Size size : mLegacyVideoSizes) {
            int sizeLines = Math.min(size.width, size.height);
            if (Math.abs((float) size.width / size.height - shape) < 0.01f
                    && sizeLines <= lines && sizeLines > fewerLines
                    && Math.max(size.width, size.height) <= longest) {
                Log.i(TAG, "LEGACY: the camera lists " + size.width + "x" + size.height
                        + " in the view's shape");
                return true;
            }
        }
        return false;
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aRecordingThroughATallViewIsTheViewsShape() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<CameraView> view = new AtomicReference<>();
            CountDownLatch opened = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                // The activity's own camera stays closed, so this view has the camera.
                activity.getCameraView().close();
                DisplayMetrics screen = activity.getResources().getDisplayMetrics();
                int height = screen.heightPixels * 3 / 4;
                int width = height * VIEW_WIDTH / VIEW_HEIGHT;
                CameraView camera = new CameraView(activity);
                camera.setMatchPreviewAspectRatio(true);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                FrameLayout root = new FrameLayout(activity);
                root.addView(camera, new FrameLayout.LayoutParams(width, height, Gravity.CENTER));
                activity.setContentView(root);
                view.set(camera);
            });
            CameraView camera = view.get();
            awaitLaidOut(camera);
            DeviceState.onMain(camera::open);
            assertTrue("the camera opened", opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            SystemClock.sleep(1_000);

            int viewWidth = DeviceState.onMain(camera::getWidth);
            int viewHeight = DeviceState.onMain(camera::getHeight);
            int[] upright = record(camera);
            Log.i(TAG, mBackend + ": view " + viewWidth + "x" + viewHeight
                    + ", recording upright " + upright[0] + "x" + upright[1]);
            double viewShape = (double) viewWidth / viewHeight;
            double recordedShape = (double) upright[0] / upright[1];
            if (mBackend == CameraView.Backend.LEGACY
                    && !legacyCameraRecordsTheShape(viewWidth, viewHeight)) {
                assertTrue("the old API's recording is the camera's whole frame, which is "
                        + "wider than the view", recordedShape > viewShape * 1.1);
                assertTrue("held upright, it is portrait", upright[1] > upright[0]);
            } else {
                assertEquals("the recording is the view's shape", viewShape, recordedShape,
                        0.02 * viewShape);
            }
            DeviceState.onMain(camera::close);
        }
    }

    private static void awaitLaidOut(@NonNull CameraView camera) {
        long deadline = SystemClock.elapsedRealtime() + TIMEOUT_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (DeviceState.onMain(() -> camera.isAttachedToWindow() && camera.getWidth() > 0)) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the view was never laid out");
    }

    /**
     * Records a couple of seconds, keeps a frame of it, and returns its upright width and height:
     * the size it is stored at, turned by its tag.
     */
    @NonNull
    private int[] record(@NonNull CameraView camera) throws Exception {
        File file = new File(proofDirectory(), mBackend + "-20x9.mp4");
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
        assertTrue("the recording finished", finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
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
            Log.i(TAG, mBackend + ": recorded " + width + "x" + height + " turned " + rotation);
            Bitmap frame = retriever.getFrameAtTime(RECORD_MILLIS * 500L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame != null) {
                save(mBackend + "-20x9-frame.png", frame);
            }
            return rotation % 180 != 0 ? new int[] {height, width} : new int[] {width, height};
        } finally {
            retriever.release();
        }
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
                .getExternalFilesDir(null), "recording-crop-proof");
        directory.mkdirs();
        return directory;
    }
}
