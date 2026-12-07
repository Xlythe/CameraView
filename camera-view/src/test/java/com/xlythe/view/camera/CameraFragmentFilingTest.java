package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;

import com.xlythe.fragment.camera.CameraFragment;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * CameraFragment's capture button takes pictures and records videos without a file, so every
 * capture it makes is filed where the gallery looks and reaches a subclass by uri.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@LooperMode(LooperMode.Mode.PAUSED)
public class CameraFragmentFilingTest {
    /** Overrides only the callbacks a capture without a file reaches. */
    public static class FilingFragment extends CameraFragment {
        final List<Uri> saved = new ArrayList<>();
        final List<File> captured = new ArrayList<>();

        @Nullable
        @Override
        public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                @Nullable Bundle savedInstanceState) {
            Context context = inflater.getContext();
            FrameLayout root = new FrameLayout(context);

            FrameLayout holder = new FrameLayout(context);
            holder.setId(R.id.layout_camera);
            CameraView camera = newCamera(context);
            camera.setId(R.id.camera);
            holder.addView(camera);
            Button capture = new Button(context);
            capture.setId(R.id.capture);
            holder.addView(capture);
            root.addView(holder);

            FrameLayout permissions = new FrameLayout(context);
            permissions.setId(R.id.layout_permissions);
            View request = new View(context);
            request.setId(R.id.request_permissions);
            permissions.addView(request);
            root.addView(permissions);
            return root;
        }

        /** The CameraView the layout holds, which keeps the file each capture is handed. */
        CameraViewFilingTest.RecordingCameraView newCamera(Context context) {
            return new CameraViewFilingTest.RecordingCameraView(context);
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
        public void onImageCaptured(File file) {
            captured.add(file);
        }

        @Override
        public void onVideoCaptured(File file) {
            captured.add(file);
        }
    }

    /**
     * A fragment whose CameraView takes pictures and records into the app's own files, as a
     * messaging app's does for the conversation: it overrides the no-file captures.
     */
    public static class OwnFilesFragment extends FilingFragment {
        @Override
        CameraViewFilingTest.RecordingCameraView newCamera(Context context) {
            return new OwnFilesCameraView(context);
        }
    }

    /** Puts every capture without a file into a file of the app's own. */
    public static class OwnFilesCameraView extends CameraViewFilingTest.RecordingCameraView {
        public OwnFilesCameraView(Context context) {
            super(context);
        }

        @Override
        public void takePicture() {
            takePicture(new File(getContext().getFilesDir(), "conversation.jpg"));
        }

        @Override
        public void startRecording() {
            startRecording(new File(getContext().getFilesDir(), "conversation.mp4"));
        }
    }

    private Application context;
    private FilingFragment fragment;
    private CameraViewFilingTest.RecordingCameraView camera;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
                // androidx.core declares this for its not-exported receivers in a manifest a
                // library's unit tests do not merge in.
                context.getPackageName() + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION");
        host(new FilingFragment());
    }

    /** Shows a fragment in a resumed activity, as the one under test. */
    private void host(FilingFragment hosted) {
        FragmentActivity activity = Robolectric.buildActivity(FragmentActivity.class)
                .create().start().resume().get();
        fragment = hosted;
        activity.getSupportFragmentManager().beginTransaction()
                .add(fragment, "camera").commitNow();
        camera = fragment.requireView().findViewById(R.id.camera);
    }

    @Test
    public void aTapTakesAPictureThatIsFiled() throws Exception {
        View capture = fragment.requireView().findViewById(R.id.capture);
        long now = SystemClock.uptimeMillis();
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, now, now));
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_UP, now, now + 20));
        ShadowLooper.idleMainLooper();

        assertEquals(1, camera.pictures.size());
        File picture = camera.pictures.get(0);
        assertEquals("the tap took the no-file path",
                CameraView.captureDirectory(context), picture.getParentFile());

        camera.showImageConfirmation(write(picture));
        awaitSaved();

        assertEquals(1, fragment.saved.size());
        assertTrue(fragment.saved.get(0).toString().startsWith(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString()));
        assertEquals(0, fragment.captured.size());
    }

    /**
     * A quick tap is a tap however long the main thread took to get to it. A busy thread had
     * turned one into the end of a hold, which takes nothing.
     */
    @Test
    public void aTapReachedLateIsStillATap() throws Exception {
        View capture = fragment.requireView().findViewById(R.id.capture);
        long now = SystemClock.uptimeMillis();
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, now, now));
        // As long as a hold, on the wall clock, between handling the two halves of the tap.
        Thread.sleep(ViewConfiguration.getLongPressTimeout() + 100);
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_UP, now, now + 20));
        ShadowLooper.idleMainLooper();

        assertEquals("a 20 ms tap took a picture", 1, camera.pictures.size());
        assertEquals("and recorded nothing", 0, camera.videos.size());
    }

    @Test
    public void aHoldRecordsAVideoThatIsFiled() throws Exception {
        View capture = fragment.requireView().findViewById(R.id.capture);
        long now = SystemClock.uptimeMillis();
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, now, now));
        ShadowLooper.shadowMainLooper()
                .idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 50));

        assertEquals(1, camera.videos.size());
        File video = camera.videos.get(0);
        assertEquals(CameraView.captureDirectory(context), video.getParentFile());

        camera.showVideoConfirmation(write(video));
        awaitSaved();

        assertEquals(1, fragment.saved.size());
        assertTrue(fragment.saved.get(0).toString().startsWith(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI.toString()));
        assertEquals(0, fragment.captured.size());
    }

    /**
     * A CameraView that takes pictures into the app's own files gets the button's tap there,
     * reported by file, and nothing reaches the gallery.
     */
    @Test
    public void aTapTakesAPictureIntoTheAppsOwnFile() throws Exception {
        host(new OwnFilesFragment());
        View capture = fragment.requireView().findViewById(R.id.capture);
        long now = SystemClock.uptimeMillis();
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, now, now));
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_UP, now, now + 20));
        ShadowLooper.idleMainLooper();

        assertEquals(1, camera.pictures.size());
        File picture = camera.pictures.get(0);
        assertEquals(new File(context.getFilesDir(), "conversation.jpg"), picture);

        camera.showImageConfirmation(write(picture));
        ShadowLooper.idleMainLooper();

        assertEquals(Collections.singletonList(picture), fragment.captured);
        assertEquals(0, fragment.saved.size());
    }

    /**
     * And the hold's video, as in 3.0: the hold records through startRecording(), which the
     * CameraView overrides.
     */
    @Test
    public void aHoldRecordsIntoTheAppsOwnFile() throws Exception {
        host(new OwnFilesFragment());
        View capture = fragment.requireView().findViewById(R.id.capture);
        long now = SystemClock.uptimeMillis();
        capture.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, now, now));
        ShadowLooper.shadowMainLooper()
                .idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 50));

        assertEquals(1, camera.videos.size());
        File video = camera.videos.get(0);
        assertEquals(new File(context.getFilesDir(), "conversation.mp4"), video);

        camera.showVideoConfirmation(write(video));
        ShadowLooper.idleMainLooper();

        assertEquals(Collections.singletonList(video), fragment.captured);
        assertEquals(0, fragment.saved.size());
    }

    private static MotionEvent touch(int action, long downTime, long eventTime) {
        return MotionEvent.obtain(downTime, eventTime, action, 0f, 0f, 0);
    }

    private static File write(File file) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(new byte[] {1, 2, 3});
        }
        return file;
    }

    /** Runs the main looper until filing, which happens on a thread of its own, has reported. */
    private void awaitSaved() throws InterruptedException {
        // Generous, because a loaded machine can starve that thread for seconds; the loop ends
        // as soon as it reports, so a passing run is no slower.
        long deadline = System.currentTimeMillis() + 30_000;
        while (fragment.saved.isEmpty() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
        }
    }
}
