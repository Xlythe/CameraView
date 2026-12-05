package com.xlythe.view.camera;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.view.MotionEvent;

import com.xlythe.view.camera.v2.FakeCamera2;
import com.xlythe.view.camera.viewer.MediaView;
import com.xlythe.view.camera.viewer.MediaViewTestHooks;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLog;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@LooperMode(LooperMode.Mode.PAUSED)
public class CameraViewTest {

    private Context context;
    private CameraView cameraView;

    @Before
    public void setup() {
        context = RuntimeEnvironment.application;
        cameraView = new CameraView(context);
    }

    @Test
    public void testInitialProperties() {
        assertNotNull(cameraView);
        assertEquals(CameraView.Quality.HIGH, cameraView.getQuality());
        assertTrue(cameraView.isPinchToZoomEnabled());
    }

    @Test
    public void programmaticConstructionCreatesPreviewViews() {
        // The preview, the confirmation view, the sweep guide, the grid, the level, the countdown,
        // the exposure tools, focus peaking, and the focus reticle over them.
        assertEquals(9, cameraView.getChildCount());
        assertNotNull(cameraView.asTextureView());
    }

    @Test
    public void tapsClickButDragsDoNot() {
        AtomicInteger clicks = new AtomicInteger();
        cameraView.setOnClickListener(view -> clicks.incrementAndGet());
        cameraView.layout(0, 0, 200, 200);
        long now = SystemClock.uptimeMillis();

        cameraView.onTouchEvent(MotionEvent.obtain(now, now,
                MotionEvent.ACTION_DOWN, 50, 50, 0));
        cameraView.onTouchEvent(MotionEvent.obtain(now, now + 10,
                MotionEvent.ACTION_UP, 50, 50, 0));
        assertEquals(1, clicks.get());

        cameraView.onTouchEvent(MotionEvent.obtain(now, now + 20,
                MotionEvent.ACTION_DOWN, 50, 50, 0));
        cameraView.onTouchEvent(MotionEvent.obtain(now, now + 30,
                MotionEvent.ACTION_MOVE, 150, 150, 0));
        cameraView.onTouchEvent(MotionEvent.obtain(now, now + 40,
                MotionEvent.ACTION_UP, 150, 150, 0));
        assertEquals(1, clicks.get());
    }

    @Test
    public void testPropertySetters() {
        cameraView.setQuality(CameraView.Quality.MAX);
        assertEquals(CameraView.Quality.MAX, cameraView.getQuality());

        cameraView.setPinchToZoomEnabled(false);
        assertFalse(cameraView.isPinchToZoomEnabled());
    }

    /** A time-lapse speed is kept for the next recording; 1 is normal, and below that is not. */
    @Test
    public void theTimeLapseSpeedRoundTrips() {
        assertEquals("recordings play at the speed they happened", 1,
                cameraView.getTimeLapseSpeed());

        cameraView.setTimeLapseSpeed(120);

        assertEquals(120, cameraView.getTimeLapseSpeed());
        assertThrows(IllegalArgumentException.class, () -> cameraView.setTimeLapseSpeed(0));
        assertEquals("a refused speed changes nothing", 120, cameraView.getTimeLapseSpeed());
    }

    @Test
    public void optionalCameraControlsRoundTrip() {
        cameraView.setDynamicRange(CameraView.DynamicRange.HDR);
        cameraView.setExtension(CameraView.Extension.NIGHT);
        cameraView.setStabilizationEnabled(true);
        cameraView.setExposureCompensation(2);
        cameraView.setTorchEnabled(true);
        cameraView.setLowLightBoostEnabled(true);
        cameraView.setMotionPhotoEnabled(true);

        assertEquals(CameraView.DynamicRange.HDR, cameraView.getDynamicRange());
        assertEquals(CameraView.Extension.NIGHT, cameraView.getExtension());
        assertTrue(cameraView.isStabilizationEnabled());
        assertEquals(2, cameraView.getExposureCompensation());
        assertFalse("low-light boost turns the torch off", cameraView.isTorchEnabled());
        assertTrue(cameraView.isLowLightBoostEnabled());
        assertTrue(cameraView.isMotionPhotoEnabled());
        assertFalse(cameraView.isDynamicRangeSupported(CameraView.DynamicRange.HDR));
        assertFalse(cameraView.isExtensionSupported(CameraView.Extension.NIGHT));
        assertTrue(cameraView.isExtensionSupported(CameraView.Extension.NONE));
        assertFalse(cameraView.isStabilizationSupported());
        assertFalse(cameraView.isExposureCompensationSupported());
        assertEquals(0f, cameraView.getExposureCompensationStep(), 0f);
        assertFalse(cameraView.isLowLightBoostSupported());
        assertFalse("there is no encoder to feed", cameraView.isMotionPhotoSupported());
    }
    @Test
    public void lifecycleTracksWaitingAndClosedInternally() throws Exception {
        assertEquals("CLOSED", lifecycleState(cameraView));
        cameraView.open();
        assertEquals("WAITING_FOR_SURFACE", lifecycleState(cameraView));
        assertFalse(cameraView.isOpen());

        cameraView.open();
        cameraView.close();
        assertEquals("CLOSED", lifecycleState(cameraView));
    }

    @Test
    public void backgroundLifecycleCallsAreSerializedOnMainLooper() throws Exception {
        Thread thread = new Thread(cameraView::open);
        thread.start();
        thread.join();

        assertEquals("CLOSED", lifecycleState(cameraView));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("WAITING_FOR_SURFACE", lifecycleState(cameraView));
    }

    /**
     * A lens switch asked for off the main thread happens on it, as open and close do. Camera2
     * switched on the caller's thread, and frame analysis stopped once it switched back.
     */
    @Test
    public void aLensSwitchOffTheMainThreadHappensOnIt() throws Exception {
        FakeCamera2.addBackAndFrontCameras(context);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2);
        try {
            CameraView camera2 = new CameraView(context);
            assertFalse(camera2.isUsingFrontFacingCamera());

            Thread toggle = new Thread(camera2::toggleCamera);
            toggle.start();
            toggle.join();
            assertFalse("not switched on the caller's thread", camera2.isUsingFrontFacingCamera());
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(camera2.isUsingFrontFacingCamera());

            Thread back = new Thread(() -> camera2.setLensFacing(CameraView.LensFacing.BACK));
            back.start();
            back.join();
            assertTrue("not switched on the caller's thread", camera2.isUsingFrontFacingCamera());
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse(camera2.isUsingFrontFacingCamera());

            // On the main thread it still switches at once.
            camera2.toggleCamera();
            assertTrue(camera2.isUsingFrontFacingCamera());
        } finally {
            CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        }
    }

    /**
     * Setters called off the main thread are posted to it rather than changing the view under it,
     * and the first such call is logged, once, by name.
     */
    @Test
    public void settersOffTheMainThreadWaitForIt() throws Exception {
        onAnotherThread(() -> {
            cameraView.setQuality(CameraView.Quality.LOW);
            cameraView.setFlash(CameraView.Flash.OFF);
            cameraView.setPinchToZoomEnabled(false);
            cameraView.setImageConfirmationEnabled(true);
            cameraView.setMaxVideoDuration(5000);
            cameraView.setExposureCompensation(2);
            cameraView.setFocusReticleEnabled(false);
        });

        assertEquals(CameraView.Quality.HIGH, cameraView.getQuality());
        assertEquals(CameraView.Flash.AUTO, cameraView.getFlash());
        assertTrue(cameraView.isPinchToZoomEnabled());
        assertFalse(cameraView.isImageConfirmationEnabled());
        assertEquals(CameraView.INDEFINITE_VIDEO_DURATION, cameraView.getMaxVideoDuration());
        assertEquals(0, cameraView.getExposureCompensation());
        assertTrue(cameraView.isFocusReticleEnabled());

        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(CameraView.Quality.LOW, cameraView.getQuality());
        assertEquals(CameraView.Flash.OFF, cameraView.getFlash());
        assertFalse(cameraView.isPinchToZoomEnabled());
        assertTrue(cameraView.isImageConfirmationEnabled());
        assertEquals(5000, cameraView.getMaxVideoDuration());
        assertEquals(2, cameraView.getExposureCompensation());
        assertFalse(cameraView.isFocusReticleEnabled());
        assertEquals(Collections.singletonList("setQuality"), offMainThreadWarnings());
    }

    /**
     * An action asked for off the main thread starts on it, and what it reports arrives there: a
     * picture with the camera closed fails, on the main thread, once the main thread runs.
     */
    @Test
    public void anActionOffTheMainThreadStartsOnIt() throws Exception {
        List<Thread> failedOn = new ArrayList<>();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}

            @Override public void onFailure() {
                failedOn.add(Thread.currentThread());
            }
        });
        File picture = new File(context.getCacheDir(), "picture.jpg");

        onAnotherThread(() -> cameraView.takePicture(picture));
        assertTrue(failedOn.isEmpty());

        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(Collections.singletonList(Looper.getMainLooper().getThread()), failedOn);
    }

    /** The static setter keeps to the same rule as the rest. */
    @Test
    public void setDefaultBackendOffTheMainThreadWaitsForIt() throws Exception {
        try {
            onAnotherThread(() -> CameraView.setDefaultBackend(CameraView.Backend.LEGACY));
            assertEquals(CameraView.Backend.AUTO, CameraView.getDefaultBackend());

            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(CameraView.Backend.LEGACY, CameraView.getDefaultBackend());
        } finally {
            CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        }
    }

    /** A mistake made off the main thread is still thrown at the caller. */
    @Test
    public void aMistakeOffTheMainThreadIsThrownAtTheCaller() throws Exception {
        AtomicReference<IllegalStateException> confirmed = new AtomicReference<>();
        AtomicReference<IllegalStateException> analyzed = new AtomicReference<>();
        onAnotherThread(() -> {
            try {
                cameraView.confirmPicture();
            } catch (IllegalStateException e) {
                confirmed.set(e);
            }
            try {
                cameraView.startFrameAnalysis(frame -> {});
            } catch (IllegalStateException e) {
                analyzed.set(e);
            }
        });

        assertNotNull("nothing awaits confirmation", confirmed.get());
        assertNotNull("the camera is closed", analyzed.get());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertFalse(cameraView.isAnalyzingFrames());
    }

    /**
     * A posted call that can no longer run once it reaches the main thread is logged there, not
     * thrown, which on the main thread would end the app. Here the first of two rejections from
     * another thread clears the picture the second was for.
     */
    @Test
    public void aPostedCallThatCanNoLongerRunIsLogged() throws Exception {
        File picture = File.createTempFile("picture", ".jpg", context.getCacheDir());
        // Read inline, the confirmation has let go of the file before the rejection deletes it,
        // which Windows refuses while a worker still reads it.
        for (int i = 0; i < cameraView.getChildCount(); i++) {
            if (cameraView.getChildAt(i) instanceof MediaView) {
                MediaViewTestHooks.workInline((MediaView) cameraView.getChildAt(i));
            }
        }
        cameraView.setImageConfirmationEnabled(true);
        cameraView.showImageConfirmation(picture);
        assertTrue(cameraView.isImageConfirmationPending());

        onAnotherThread(() -> {
            cameraView.rejectPicture();
            cameraView.rejectPicture();
        });
        assertTrue("rejected on the main thread", cameraView.isImageConfirmationPending());
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertFalse(cameraView.isImageConfirmationPending());
        assertFalse(picture.exists());
        List<String> errors = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag(CameraView.TAG)) {
            if (item.type == Log.ERROR) {
                errors.add(item.msg);
            }
        }
        assertEquals(Collections.singletonList(
                "rejectPicture() could not run once it reached the main thread"), errors);
    }

    /**
     * A view built off the main thread applies its own attributes at once, since no other thread
     * can reach it before it is built.
     */
    @Test
    public void aViewBuiltOffTheMainThreadAppliesItsAttributesAtOnce() throws Exception {
        AttributeSet attrs = Robolectric.buildAttributeSet()
                .addAttribute(R.attr.quality, "low")
                .addAttribute(R.attr.flash, "off")
                .build();
        AtomicReference<CameraView> built = new AtomicReference<>();

        onAnotherThread(() -> built.set(new CameraView(context, attrs)));

        assertEquals(CameraView.Quality.LOW, built.get().getQuality());
        assertEquals(CameraView.Flash.OFF, built.get().getFlash());
        assertTrue(offMainThreadWarnings().isEmpty());
    }

    /**
     * Runs on a thread of its own and waits for it, failing with whatever it threw. The thread
     * has a looper, as a view needs to be built on one.
     */
    private static void onAnotherThread(Runnable runnable) throws InterruptedException {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        CountDownLatch ran = new CountDownLatch(1);
        HandlerThread thread = new HandlerThread("caller");
        thread.start();
        try {
            new Handler(thread.getLooper()).post(() -> {
                try {
                    runnable.run();
                } catch (Throwable t) {
                    thrown.set(t);
                }
                ran.countDown();
            });
            assertTrue("the other thread never ran", ran.await(5, TimeUnit.SECONDS));
        } finally {
            thread.quit();
        }
        if (thrown.get() != null) {
            throw new AssertionError("the other thread threw", thrown.get());
        }
    }

    /** The methods named by warnings of calls from another thread, in the order logged. */
    private static List<String> offMainThreadWarnings() {
        List<String> methods = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag(CameraView.TAG)) {
            if (item.type == Log.WARN && item.msg.contains("off the main thread")) {
                methods.add(item.msg.substring(0, item.msg.indexOf("()")));
            }
        }
        return methods;
    }

    private static String lifecycleState(CameraView view) throws Exception {
        java.lang.reflect.Field state = CameraView.class.getDeclaredField("mStatus");
        state.setAccessible(true);
        return state.get(view).toString();
    }
}
