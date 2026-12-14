package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.viewer.MediaListener;
import com.xlythe.view.camera.viewer.MediaView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A capture awaiting confirmation opens looking exactly as its preview did, cropped to the view
 * rather than fitted inside it, so nothing jumps when it replaces the preview.
 *
 * <p>Three frames are set against what is on screen once the confirmation shows: the preview as
 * it was just before the capture, the capture itself cut to the view's shape as a preview crops
 * its stream, and the capture fitted inside the view with bands either side, which is how
 * MediaView shows a file by default. Each is reduced to a coarse grid of brightness and
 * correlated. The confirmation has to be the cropped capture, near enough pixel for pixel, and
 * has to look like the preview at least as much as the fitted capture would have.</p>
 *
 * <p>The emulator's cameras show a fixed, lopsided scene and its screen is far taller than any
 * capture, so a fitted picture leaves wide bands and cannot pass for a cropped one.</p>
 */
@RunWith(Parameterized.class)
public final class ConfirmationDeviceTest {
    private static final String TAG = "ConfirmationTest";

    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for exposure and white balance to settle before anything is compared. */
    private static final long SETTLE_MILLIS = 2_000;

    /** Long enough for a confirmation that has loaded to have drawn. */
    private static final long DRAWN_MILLIS = 700;

    /** How long a recording runs before it is stopped. */
    private static final long RECORDING_MILLIS = 3_000;

    /** The grid the frames are compared at, coarse enough that two captures of a scene agree. */
    private static final int GRID = 16;

    /** How closely the confirmation has to match the capture cut to the view's shape. */
    private static final double SAME_PIXELS = 0.9;

    /** How closely a playing recording has to match one of its frames cut to the view's shape. */
    private static final double SAME_RECORDING = 0.85;

    /** How well the confirmation has to correlate with the preview to count as the same scene. */
    private static final double SAME_SCENE = 0.6;

    /** The spread of brightness, as a standard deviation out of 255, below which a scene is plain. */
    private static final double PLAIN_SCENE = 6;

    /** How far apart two correlations may be and still count as the same. */
    private static final double TIE_MARGIN = 0.01;

    /** How much better the closer of a picture and its mirror image must correlate to decide. */
    private static final double DECISIVE_MARGIN = 0.15;

    /** Where in the view's height the part no system bar covers starts, as a share. */
    private static final float UNCOVERED_FROM = 0.15f;

    /** And where it ends. */
    private static final float UNCOVERED_TO = 0.9f;

    /** CameraView's background, which shows around a capture fitted inside it. */
    private static final int BACKGROUND = Color.rgb(0x11, 0x11, 0x11);

    @Parameterized.Parameters(name = "{0} {1}")
    public static Collection<Object[]> cases() {
        List<Object[]> cases = new ArrayList<>();
        for (CameraView.Backend backend : new CameraView.Backend[] {CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY}) {
            for (CameraView.LensFacing lens : new CameraView.LensFacing[] {
                    CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT}) {
                cases.add(new Object[] {backend, lens});
            }
        }
        return cases;
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;
    private final CameraView.LensFacing lensFacing;

    public ConfirmationDeviceTest(CameraView.Backend backend, CameraView.LensFacing lensFacing) {
        this.backend = backend;
        this.lensFacing = lensFacing;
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

    /**
     * A picture awaiting confirmation is the picture cropped to the view, looks like the preview
     * it replaced, and is still shown that way after the activity is recreated, as on rotation.
     * Confirming it hands over the file and brings the preview back.
     */
    @Test
    public void aPictureOpensAsThePreviewLooked() throws Exception {
        File file = File.createTempFile("confirm", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, false);
            Thread.sleep(SETTLE_MILLIS);
            Bitmap preview = ShownFrames.onScreen(camera);

            CountDownLatch confirming = new CountDownLatch(1);
            CountDownLatch shown = new CountDownLatch(1);
            AtomicBoolean failed = new AtomicBoolean();
            AtomicReference<File> captured = new AtomicReference<>();
            scenario.onActivity(activity -> activity.getCameraView().setOnImageCapturedListener(
                    new CameraView.OnImageCapturedListener() {
                        @Override public void onImageConfirmation() {
                            // Heard here, on the main thread before the file can have loaded.
                            listenForLoad(confirmationOf(activity.getCameraView()), shown,
                                    failed);
                            confirming.countDown();
                        }

                        @Override public void onImageCaptured(File saved) {
                            captured.set(saved);
                        }

                        @Override public void onFailure() {
                            failed.set(true);
                            confirming.countDown();
                        }
                    }));
            scenario.onActivity(activity -> activity.getCameraView().takePicture(file));
            assertTrue("the picture was never offered for confirmation",
                    confirming.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue("the picture failed", !failed.get());
            assertTrue("the confirmation never showed the picture",
                    shown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue("the confirmation could not show the picture", !failed.get());
            Thread.sleep(DRAWN_MILLIS);

            AtomicInteger type = new AtomicInteger();
            scenario.onActivity(activity -> {
                MediaView confirmation = confirmationOf(activity.getCameraView());
                assertEquals(View.VISIBLE, confirmation.getVisibility());
                type.set(confirmation.getMediaType());
            });
            assertEquals(MediaView.PICTURE, type.get());
            Bitmap confirmation = ShownFrames.onScreen(camera);
            Bitmap picture = ShownFrames.ofPicture(file);
            ShownFrames.save(confirmation, label("picture-confirmation"));
            ShownFrames.save(preview, label("picture-preview"));
            assertLooksLikeThePreview("picture", preview, confirmation, picture);

            // Recreated, as a rotation recreates it: the picture still waits, shown the same way.
            scenario.recreate();
            AtomicReference<CameraView> recreated = new AtomicReference<>();
            AtomicBoolean pending = new AtomicBoolean();
            scenario.onActivity(activity -> {
                recreated.set(activity.getCameraView());
                pending.set(activity.getCameraView().isImageConfirmationPending());
            });
            assertTrue("the picture no longer waits after the activity was recreated",
                    pending.get());
            awaitPicture(scenario);
            Thread.sleep(DRAWN_MILLIS);
            Bitmap restored = ShownFrames.onScreen(recreated.get());
            ShownFrames.save(restored, label("picture-recreated"));
            double same = ShownFrames.correlation(grid(restored),
                    grid(ShownFrames.centredTo(picture, restored.getWidth(),
                            restored.getHeight())));
            Log.i(TAG, label("recreated") + String.format(Locale.US,
                    " correlation with the cropped picture %.3f", same));
            assertTrue("after recreation the confirmation is not the cropped picture ("
                    + same + ")", same > SAME_PIXELS);

            AtomicReference<File> confirmed = new AtomicReference<>();
            CountDownLatch delivered = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                view.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        confirmed.set(saved);
                        delivered.countDown();
                    }

                    @Override public void onFailure() {
                        delivered.countDown();
                    }
                });
                view.confirmPicture();
                assertEquals(View.GONE, confirmationOf(view).getVisibility());
            });
            assertTrue(delivered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(file, confirmed.get());
        }
    }

    /**
     * A motion photo awaiting confirmation shows as one: cropped as its preview was, and playing
     * its clip while it is held, as a gallery does.
     */
    @Test
    public void aMotionPhotoPlaysItsClipWhileHeld() throws Exception {
        if (backend == CameraView.Backend.LEGACY) {
            // The old API keeps a motion photo's frames from YUV_420_888 preview buffers.
            DeviceState.assumeYuvBuffersWork();
        }
        File file = File.createTempFile("confirm", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, false);
            AtomicBoolean supported = new AtomicBoolean();
            scenario.onActivity(activity -> {
                activity.getCameraView().setMotionPhotoEnabled(true);
                supported.set(activity.getCameraView().isMotionPhotoSupported());
            });
            Assume.assumeTrue("this camera takes no motion photos", supported.get());
            // Long enough for the camera to have kept a clip to go with the picture.
            Thread.sleep(SETTLE_MILLIS + 2_000);

            CountDownLatch confirming = new CountDownLatch(1);
            CountDownLatch shown = new CountDownLatch(1);
            AtomicBoolean failed = new AtomicBoolean();
            scenario.onActivity(activity -> activity.getCameraView().setOnImageCapturedListener(
                    new CameraView.OnImageCapturedListener() {
                        @Override public void onImageConfirmation() {
                            listenForLoad(confirmationOf(activity.getCameraView()), shown,
                                    failed);
                            confirming.countDown();
                        }

                        @Override public void onFailure() {
                            failed.set(true);
                            confirming.countDown();
                        }
                    }));
            scenario.onActivity(activity -> activity.getCameraView().takePicture(file));
            assertTrue("the picture was never offered for confirmation",
                    confirming.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue("the motion photo failed", !failed.get());
            assertTrue("the confirmation never showed the motion photo",
                    shown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Thread.sleep(DRAWN_MILLIS);
            // A camera that delivered no frames to its clip writes a plain picture, and says so.
            Assume.assumeTrue("the camera wrote this picture without a clip",
                    MediaTags.open(file).getMotionPhoto() != null);

            AtomicInteger type = new AtomicInteger();
            scenario.onActivity(activity -> type.set(
                    confirmationOf(activity.getCameraView()).getMediaType()));
            assertEquals("the confirmation does not show a motion photo", MediaView.MOTION_PHOTO,
                    type.get());
            ShownFrames.save(ShownFrames.onScreen(camera), label("motion-still"));

            // Held, as a long press holds it: the clip plays over the still. Asked on the main
            // thread directly from here on, not through the scenario, which first waits for the
            // main thread to idle: it draws every frame of the clip, and on a busy emulator it
            // does not idle until the clip has ended.
            DeviceState.onMain(() -> confirmationOf(camera).performLongClick());
            AtomicBoolean playing = new AtomicBoolean();
            long deadline = System.currentTimeMillis() + 10_000;
            while (!playing.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(100);
                playing.set(DeviceState.onMain(() -> confirmationOf(camera).isPlaying()));
            }
            assertTrue("holding the motion photo did not play its clip", playing.get());
            Thread.sleep(300);
            ShownFrames.save(ShownFrames.onScreen(camera), label("motion-held"));

            // Let go, and the still shows again.
            DeviceState.onMain(() -> {
                MediaView confirmation = confirmationOf(camera);
                long now = android.os.SystemClock.uptimeMillis();
                android.view.MotionEvent up = android.view.MotionEvent.obtain(now, now,
                        android.view.MotionEvent.ACTION_UP, 10, 10, 0);
                confirmation.dispatchTouchEvent(up);
                up.recycle();
                assertTrue("the clip plays on once let go", !confirmation.isPlaying());
                camera.rejectPicture();
            });
        }
    }

    /**
     * A recording awaiting confirmation plays, cropped to the view as its preview was, and
     * mirrored from the front camera exactly as the preview was: the file is, and the
     * confirmation shows it as it is.
     */
    @Test
    public void aRecordingOpensAsThePreviewLooked() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        File file = File.createTempFile("confirm", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, true);
            Thread.sleep(SETTLE_MILLIS);

            CountDownLatch confirming = new CountDownLatch(1);
            CountDownLatch shown = new CountDownLatch(1);
            AtomicBoolean failed = new AtomicBoolean();
            scenario.onActivity(activity -> activity.getCameraView().setOnVideoCapturedListener(
                    new CameraView.OnVideoCapturedListener() {
                        @Override public void onVideoConfirmation() {
                            MediaView confirmation = confirmationOf(activity.getCameraView());
                            // CameraView's own listener plays the recording once it is ready;
                            // this one does the same and says when.
                            listenForLoad(confirmation, shown, failed);
                            confirming.countDown();
                        }

                        @Override public void onVideoCaptured(File saved) {}

                        @Override public void onFailure() {
                            failed.set(true);
                            confirming.countDown();
                        }
                    }));
            scenario.onActivity(activity -> activity.getCameraView().startRecording(file));
            Thread.sleep(RECORDING_MILLIS / 2);
            Bitmap preview = ShownFrames.onScreen(camera);
            Thread.sleep(RECORDING_MILLIS / 2);
            scenario.onActivity(activity -> activity.getCameraView().stopRecording());
            assertTrue("the recording was never offered for confirmation",
                    confirming.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Assume.assumeTrue("this device's encoder produced no video",
                    !failed.get() && file.length() > 0);
            assertTrue("the confirmation never showed the recording",
                    shown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue("the confirmation could not show the recording", !failed.get());
            Thread.sleep(DRAWN_MILLIS * 2);

            AtomicBoolean playing = new AtomicBoolean();
            AtomicBoolean flipped = new AtomicBoolean();
            AtomicBoolean glRuns = new AtomicBoolean();
            scenario.onActivity(activity -> {
                MediaView confirmation = confirmationOf(activity.getCameraView());
                assertEquals(MediaView.VIDEO, confirmation.getMediaType());
                playing.set(confirmation.isPlaying());
                flipped.set(confirmation.getScaleX() < 0);
                glRuns.set(activity.getCameraView().isFrameEffectSupported());
            });
            assertFalse("the confirmation was flipped", flipped.get());
            // Where GL will not run, the camera writes a front recording itself, unmirrored.
            Assume.assumeTrue("GL will not run here, so a front recording is unmirrored",
                    glRuns.get() || lensFacing != CameraView.LensFacing.FRONT);
            assertTrue("the recording is not playing", playing.get());
            Bitmap confirmation = ShownFrames.onScreen(camera);
            Bitmap frame = ShownFrames.ofRecording(file, RECORDING_MILLIS * 500);
            Assume.assumeTrue("no frame could be decoded from the recording", frame != null);
            ShownFrames.save(confirmation, label("recording-confirmation"));
            ShownFrames.save(preview, label("recording-preview"));
            assertLooksLikeThePreview("recording", preview, confirmation, frame);
            scenario.onActivity(activity -> activity.getCameraView().rejectVideo());
        }
    }

    /**
     * The confirmation is the capture cropped to the view, looks like the preview, at least as
     * much as the capture fitted inside the view would, and is the right way round.
     */
    private void assertLooksLikeThePreview(@NonNull String what, @NonNull Bitmap preview,
            @NonNull Bitmap confirmation, @NonNull Bitmap capture) {
        int width = confirmation.getWidth();
        int height = confirmation.getHeight();
        float[] shown = grid(confirmation);
        float[] before = grid(preview);
        // A phone facing a blank wall or a desk gives a scene with nothing to line up.
        Assume.assumeTrue("the scene is too plain to compare (" + spread(before) + ")",
                spread(before) > PLAIN_SCENE);
        double cropped = ShownFrames.correlation(shown,
                grid(ShownFrames.centredTo(capture, width, height)));
        double fittedLikeConfirmation = ShownFrames.correlation(shown,
                grid(fitted(capture, width, height)));
        double likePreview = ShownFrames.correlation(shown, before);
        double fittedLikePreview = ShownFrames.correlation(grid(fitted(capture, width, height)),
                before);
        double mirroredLikePreview = ShownFrames.correlation(shown,
                grid(mirror(preview)));
        String scores = String.format(Locale.US, "(%s: with the cropped capture %.3f, with the"
                        + " fitted capture %.3f; with the preview %.3f, its mirror image %.3f;"
                        + " the fitted capture with the preview %.3f)", what, cropped,
                fittedLikeConfirmation, likePreview, mirroredLikePreview, fittedLikePreview);
        Log.i(TAG, label(what) + " " + scores);

        // Where the capture has the view's shape, cropped and fitted are the same picture, and
        // only noise tells them apart; the margin lets that through.
        // A recording is compared playing, at whatever moment it has reached, against one frame
        // of it, so it matches less closely than a picture does.
        double samePixels = what.equals("picture") ? SAME_PIXELS : SAME_RECORDING;
        assertTrue("the confirmation is not the capture cropped to the view " + scores,
                cropped > samePixels && cropped >= fittedLikeConfirmation - TIE_MARGIN);
        // A recording can frame more or less than its preview did: a backend records at 16:9
        // where the preview runs at 4:3 when that is the size it has. The confirmation can only
        // be as like the preview as the recording is, so for a recording this is reported, and
        // only a picture, framed as its preview was, has to pass it.
        boolean likeThePreview =
                likePreview > SAME_SCENE && likePreview >= fittedLikePreview - TIE_MARGIN;
        if (what.equals("picture")) {
            assertTrue("the confirmation does not look like the preview it replaced " + scores,
                    likeThePreview);
        } else if (!likeThePreview) {
            Log.w(TAG, label(what) + " the recording frames the scene differently from its"
                    + " preview " + scores);
        }
        if (Math.abs(likePreview - mirroredLikePreview) > DECISIVE_MARGIN) {
            assertTrue("the confirmation is the mirror image of its preview " + scores,
                    likePreview > mirroredLikePreview);
        }
    }

    /** Opens the camera on the lens under test, with the confirmation of one kind on. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario,
            boolean video) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setLensFacing(lensFacing);
            DeviceState.turnTheFlashOff(camera);
            camera.setShutterSoundEnabled(false);
            camera.setImageConfirmationEnabled(!video);
            camera.setVideoConfirmationEnabled(video);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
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
        assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        AtomicBoolean hasLens = new AtomicBoolean();
        // Asked once the camera is open, because CameraX knows its lenses only then.
        scenario.onActivity(activity ->
                hasLens.set(activity.getCameraView().getLensFacing() == lensFacing));
        Assume.assumeTrue("this device has no " + lensFacing + " camera", hasLens.get());
        assertNotNull(held.get());
        return held.get();
    }

    /** Waits for a restored confirmation to have shown its picture. */
    private static void awaitPicture(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_SECONDS * 1000;
        AtomicInteger type = new AtomicInteger();
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity(activity ->
                    type.set(confirmationOf(activity.getCameraView()).getMediaType()));
            if (type.get() == MediaView.PICTURE) {
                // Worked out; the picture itself decodes a moment later.
                Thread.sleep(2_000);
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the recreated confirmation never showed the picture");
    }

    /**
     * Hears the confirmation load in place of CameraView's own listener, playing a recording as
     * that one does.
     */
    private static void listenForLoad(@NonNull MediaView confirmation,
            @NonNull CountDownLatch shown, @NonNull AtomicBoolean failed) {
        confirmation.setMediaListener(new MediaListener() {
            @Override public void onMediaLoaded(int type) {
                if (type == MediaView.VIDEO) {
                    confirmation.play();
                }
                shown.countDown();
            }

            @Override public void onMediaFailed() {
                failed.set(true);
                shown.countDown();
            }
        });
    }

    /** The view CameraView shows a capture in while it waits to be confirmed. */
    @NonNull
    static MediaView confirmationOf(@NonNull ViewGroup camera) {
        for (int i = 0; i < camera.getChildCount(); i++) {
            View child = camera.getChildAt(i);
            if (child instanceof MediaView) {
                return (MediaView) child;
            }
        }
        throw new AssertionError("CameraView has no confirmation view");
    }

    /** A frame fitted inside a view of a size, centred, with CameraView's background around it. */
    @NonNull
    private static Bitmap fitted(@NonNull Bitmap frame, int width, int height) {
        Bitmap fitted = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(fitted);
        canvas.drawColor(BACKGROUND);
        float scale = Math.min((float) width / frame.getWidth(),
                (float) height / frame.getHeight());
        float shownWidth = frame.getWidth() * scale;
        float shownHeight = frame.getHeight() * scale;
        float left = (width - shownWidth) / 2;
        float top = (height - shownHeight) / 2;
        canvas.drawBitmap(frame, null, new RectF(left, top, left + shownWidth, top + shownHeight),
                null);
        return fitted;
    }

    /** The standard deviation of a grid of brightness. */
    private static double spread(@NonNull float[] grid) {
        double mean = 0;
        for (float value : grid) {
            mean += value;
        }
        mean /= grid.length;
        double variance = 0;
        for (float value : grid) {
            variance += (value - mean) * (value - mean);
        }
        return Math.sqrt(variance / grid.length);
    }

    @NonNull
    private static Bitmap mirror(@NonNull Bitmap frame) {
        android.graphics.Matrix flip = new android.graphics.Matrix();
        flip.postScale(-1f, 1f);
        return Bitmap.createBitmap(frame, 0, 0, frame.getWidth(), frame.getHeight(), flip, false);
    }

    /**
     * The frame as a coarse grid of brightness, leaving out its top and bottom.
     *
     * <p>On a release that draws apps edge to edge, the status bar, the activity's title and the
     * navigation handle sit over the top and bottom of the view, on the preview and the
     * confirmation alike but not in the capture. Each frame here has the view's shape, so the
     * same share of each is left out.</p>
     */
    @NonNull
    private static float[] grid(@NonNull Bitmap bitmap) {
        int top = Math.round(bitmap.getHeight() * UNCOVERED_FROM);
        int bottom = Math.round(bitmap.getHeight() * UNCOVERED_TO);
        Bitmap uncovered = Bitmap.createBitmap(bitmap, 0, top, bitmap.getWidth(), bottom - top);
        return ShownFrames.brightness(uncovered, GRID, GRID);
    }

    @NonNull
    private String label(@NonNull String what) {
        return (backend + "-" + lensFacing + "-" + what).toLowerCase(Locale.US);
    }
}
