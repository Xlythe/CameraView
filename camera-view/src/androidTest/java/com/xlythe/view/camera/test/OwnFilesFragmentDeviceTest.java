package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresPermission;
import androidx.test.core.app.ActivityScenario;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.R;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A CameraFragment whose CameraView records and takes pictures into the app's own files, as a
 * messaging app does for a conversation, on every backend: the capture button's tap and hold,
 * and a held camera key, each land in the app's file and reach the fragment as that file, with
 * nothing filed in the gallery.
 */
@RunWith(Parameterized.class)
public final class OwnFilesFragmentDeviceTest {
    /** The tag this logs under. */
    private static final String TAG = "OwnFilesFragment";

    /** How long the camera has to open, and a capture to be reported. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long a hold records for. */
    private static final long RECORD_MILLIS = 3_000;

    /** How long the gallery is watched for a capture that shouldn't reach it. */
    private static final long NOT_FILED_MILLIS = 2_000;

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
            Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    public OwnFilesFragmentDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** A tap takes the picture into the app's own file. */
    @Test
    public void aTapTakesAPictureIntoTheAppsOwnFile() throws Exception {
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            OwnFilesFragment fragment = host(scenario);
            press(scenario, fragment, 0);

            File picture = fragment.awaitCapture(".jpg");
            assertTrue(backend + " wrote nothing to " + picture, picture.length() > 0);
            assertNothingFiled(fragment);
        }
    }

    /** A hold records the video into the app's own file, and it plays. */
    @Test
    public void aHoldRecordsIntoTheAppsOwnFile() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            OwnFilesFragment fragment = host(scenario);
            press(scenario, fragment, ViewConfiguration.getLongPressTimeout() + RECORD_MILLIS);

            File video = fragment.awaitCapture(".mp4");
            assertPlays(video);
            assertEquals("the hold started one recording", 1, fragment.recordStarts.get());
            assertNothingFiled(fragment);
        }
    }

    /** A held camera key records the video into the app's own file, and it plays. */
    @Test
    public void aHeldCameraKeyRecordsIntoTheAppsOwnFile() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            OwnFilesFragment fragment = host(scenario);
            scenario.onActivity(activity -> fragment.camera.onKeyDown(KeyEvent.KEYCODE_CAMERA,
                    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAMERA)));
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + RECORD_MILLIS);
            scenario.onActivity(activity -> fragment.camera.onKeyUp(KeyEvent.KEYCODE_CAMERA,
                    new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CAMERA)));

            File video = fragment.awaitCapture(".mp4");
            assertPlays(video);
            assertNothingFiled(fragment);
        }
    }

    /** Puts an {@link OwnFilesFragment} in the activity and waits for its camera to open. */
    @NonNull
    private OwnFilesFragment host(@NonNull ActivityScenario<FragmentTestActivity> scenario)
            throws InterruptedException {
        AtomicReference<OwnFilesFragment> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            OwnFilesFragment fragment = new OwnFilesFragment();
            held.set(fragment);
            activity.getSupportFragmentManager().beginTransaction()
                    .replace(android.R.id.content, fragment, FragmentTestActivity.FRAGMENT_TAG)
                    .commitNow();
        });
        OwnFilesFragment fragment = held.get();
        assertTrue("the " + backend + " backend did not open "
                        + DeviceState.whyTheCameraMightNotOpen(),
                fragment.opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        DeviceState.turnTheFlashOff(fragment.camera);
        scenario.onActivity(activity -> fragment.camera.setShutterSoundEnabled(false));
        return fragment;
    }

    /** Presses the capture button and lets it go after {@code millis}: a tap, or a hold. */
    private static void press(@NonNull ActivityScenario<FragmentTestActivity> scenario,
            @NonNull OwnFilesFragment fragment, long millis) {
        long down = SystemClock.uptimeMillis();
        scenario.onActivity(activity -> touch(fragment, MotionEvent.ACTION_DOWN, down));
        SystemClock.sleep(Math.max(millis, 50));
        scenario.onActivity(activity -> touch(fragment, MotionEvent.ACTION_UP, down));
    }

    private static void touch(@NonNull OwnFilesFragment fragment, int action, long down) {
        View capture = fragment.requireView().findViewById(R.id.capture);
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                capture.getWidth() / 2f, capture.getHeight() / 2f, 0);
        capture.dispatchTouchEvent(event);
        event.recycle();
    }

    /** Fails if a player can't open the video, or it plays for no time at all. */
    private void assertPlays(@NonNull File video) throws Exception {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(video.getAbsolutePath());
            String duration =
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            Log.i(TAG, backend + " recorded " + video.getName() + ": " + video.length()
                    + " bytes, " + duration + " ms");
            assertNotNull(backend + " recorded a video with no duration", duration);
            assertTrue(backend + " recorded a video that plays for " + duration + " ms",
                    Long.parseLong(duration) > 0);
        } finally {
            try {
                reader.release();
            } catch (Exception ignored) {
                // Declared to throw an IOException from API 29, though there is nothing to undo.
            }
        }
    }

    /** Fails if anything reached the gallery, waiting a while for a capture on its way there. */
    private void assertNothingFiled(@NonNull OwnFilesFragment fragment) {
        SystemClock.sleep(NOT_FILED_MILLIS);
        assertEquals(backend + " filed a capture in the gallery: " + fragment.saved,
                0, fragment.saved.size());
        assertEquals(backend + " reported a failure", 0, fragment.failures.get());
    }

    /** A CameraFragment around an {@link OwnFilesCameraView}, which counts what it is told. */
    public static final class OwnFilesFragment extends CameraFragment {
        /** Counted down once the camera opens. */
        final CountDownLatch opened = new CountDownLatch(1);

        /** Counted down once a capture reaches the fragment as a file, and which. */
        final CountDownLatch captured = new CountDownLatch(1);

        final AtomicReference<File> capturedFile = new AtomicReference<>();

        /** What reached the gallery, which should be nothing. */
        final List<Uri> saved = new CopyOnWriteArrayList<>();

        /** How many recordings started, and captures failed. */
        final AtomicInteger recordStarts = new AtomicInteger();

        final AtomicInteger failures = new AtomicInteger();

        /** The camera in the layout. */
        OwnFilesCameraView camera;

        @Override
        public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                @Nullable Bundle savedInstanceState) {
            Context context = inflater.getContext();
            FrameLayout root = new FrameLayout(context);
            FrameLayout holder = new FrameLayout(context);
            holder.setId(R.id.layout_camera);
            camera = new OwnFilesCameraView(context);
            camera.setId(R.id.camera);
            holder.addView(camera, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            Button capture = new Button(context);
            capture.setId(R.id.capture);
            holder.addView(capture, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            root.addView(holder);
            FrameLayout prompt = new FrameLayout(context);
            prompt.setId(R.id.layout_permissions);
            Button request = new Button(context);
            request.setId(R.id.request_permissions);
            prompt.addView(request);
            root.addView(prompt);
            return root;
        }

        @Override
        public void onCameraOpened() {
            opened.countDown();
        }

        @Override
        protected void onRecordStart() {
            recordStarts.incrementAndGet();
        }

        @Override
        public void onImageCaptured(@NonNull File file) {
            capturedFile.set(file);
            captured.countDown();
        }

        @Override
        public void onVideoCaptured(@NonNull File file) {
            capturedFile.set(file);
            captured.countDown();
        }

        @Override
        public void onImageSaved(@NonNull Uri uri) {
            saved.add(uri);
        }

        @Override
        public void onVideoSaved(@NonNull Uri uri) {
            saved.add(uri);
        }

        @Override
        public void onFailure() {
            failures.incrementAndGet();
        }

        /** The file a capture reached the fragment as, failing unless it is the app's own. */
        @NonNull
        File awaitCapture(@NonNull String suffix) throws InterruptedException {
            assertTrue("no capture reached the fragment",
                    captured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            File file = capturedFile.get();
            assertNotNull(file);
            assertTrue(file + " is not the app's own " + suffix,
                    file.getName().startsWith(OwnFilesCameraView.PREFIX)
                            && file.getName().endsWith(suffix)
                            && file.getParentFile().equals(requireContext().getFilesDir()));
            return file;
        }
    }

    /** A CameraView that takes its pictures and records its videos into the app's own files. */
    public static final class OwnFilesCameraView extends CameraView {
        /** What the app's own files are named from. */
        static final String PREFIX = "conversation-";

        public OwnFilesCameraView(Context context) {
            super(context);
        }

        @Override
        public void takePicture() {
            takePicture(ownFile(".jpg"));
        }

        @RequiresPermission(Manifest.permission.RECORD_AUDIO)
        @Override
        public void startRecording() {
            startRecording(ownFile(".mp4"));
        }

        @NonNull
        private File ownFile(@NonNull String suffix) {
            File file = new File(getContext().getFilesDir(),
                    PREFIX + SystemClock.elapsedRealtimeNanos() + suffix);
            file.deleteOnExit();
            return file;
        }
    }
}
