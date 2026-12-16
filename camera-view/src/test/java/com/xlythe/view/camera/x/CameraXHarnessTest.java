package com.xlythe.view.camera.x;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import android.content.Context;
import android.graphics.ColorSpace;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.ColorSpaceProfiles;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.FakeImage;
import android.media.ImageReader;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.extensions.ExtensionMode;
import androidx.camera.video.Recording;

import com.xlythe.view.camera.Barcode;
import com.xlythe.view.camera.CameraXFrameAnalyzer;
import androidx.lifecycle.Lifecycle;

import androidx.annotation.NonNull;
import androidx.camera.core.ImageCapture;

import com.xlythe.view.camera.Burst;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.FakeLocation;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.MotionRecorderAccess;
import com.xlythe.view.camera.SegmenterUnavailableTest;
import com.xlythe.view.camera.gl.TimeLapse;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.TextureViewResizes;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.function.Predicate;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;


/**
 * The CameraX backend driven against Robolectric's camera2 shadows.
 *
 * <p>Deliberately one test method. ProcessCameraProvider is a process singleton that refuses to
 * be configured twice, while Robolectric resets the shadowed camera service between methods but
 * reuses the process across them, so a second method would find a provider holding information
 * about cameras the shadow no longer knows and fail to bind for reasons unrelated to the code
 * under test. One method walks the lifecycle instead, which is closer to real use anyway.</p>
 *
 * <p>See {@link FakeCameraXHost} for what the harness arranges.</p>
 *
 * <p>What is deliberately not here is anything that makes CameraX share one camera stream between
 * several outputs - a second preview for a custom stream, or a recording alongside the still
 * capture. CameraX shares a stream by copying it through an OpenGL processor, and there is no GL
 * off a device: {@code GLUtils.getGlVersionNumber} reads a version string that comes back null and
 * fails before any of this library's code runs. Both are covered against the Camera2 backend
 * instead.</p>
 *
 * <p>That rules out {@code startRecording}, and {@code attachSurface} and {@code detachSurface}
 * for an encoder's stream, from this harness specifically - each one binds a second output and
 * dies in the GL initializer before reaching anything worth asserting. They are exercised on
 * hardware by the device matrix, which runs all three backends. A frame stream is the exception:
 * CameraX's own analysis reads its frames, which needs no GL.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class})
public class CameraXHarnessTest {
    /** The back camera's exposure range. */
    private static final Range<Integer> BACK_EXPOSURE_RANGE = new Range<>(-12, 12);
    /** The front camera's, which only goes one way and so counts as none. */
    private static final Range<Integer> FRONT_EXPOSURE_RANGE = new Range<>(0, 4);

    @Before
    public void resetShadows() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowConfigurableCameraDevice.reset();
        ShadowFrameSurfaceTexture.reset();
    }

    @Test
    public void theBackendBindsReportsCapabilitiesSwitchesLensAndCloses() throws Exception {
        // Requests are recorded for the exposure step, and no callbacks are delivered, which is
        // the shipped shadow's behaviour that the rest of this harness was written against.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);
        // A provider left by an earlier test class describes that test's cameras.
        FakeCameraXHost.shutDownCameraX();
        ShadowInjectableImageReader.reset();
        FakeCameraXHost host = new FakeCameraXHost();
        // Only the back camera can compensate, so the steps below that run on the front camera
        // still see one that declines.
        Context application = RuntimeEnvironment.getApplication();
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, BACK_EXPOSURE_RANGE);
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, new Rational(1, 6));
        FakeCamera2.setCharacteristic(application, FakeCamera2.FRONT_ID,
                CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, FRONT_EXPOSURE_RANGE);
        FakeCamera2.setCharacteristic(application, FakeCamera2.FRONT_ID,
                CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, new Rational(1, 3));
        // Only the back camera lists Display P3, so exerciseColorSpace sees a lens that cannot.
        if (Build.VERSION.SDK_INT >= 34) {
            FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                    CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES,
                    displayP3ForJpeg());
        }
        // Only the back camera lists processing levels and OIS, for exerciseProcessing.
        int[] everyLevel = {CameraMetadata.NOISE_REDUCTION_MODE_OFF,
                CameraMetadata.NOISE_REDUCTION_MODE_FAST,
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY};
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, everyLevel);
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, everyLevel);
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
                new int[] {CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON});
        // The back camera exposes by hand, for exerciseLongExposure.
        int[] capabilities = application.getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.BACK_ID)
                .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        int[] manual = capabilities == null ? new int[1]
                : Arrays.copyOf(capabilities, capabilities.length + 1);
        manual[manual.length - 1] = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR;
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, manual);
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, new Range<>(50, 3200));
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE,
                new Range<>(100_000L, TimeUnit.SECONDS.toNanos(30)));
        // And balances white for presets, for exerciseWhiteBalanceWithManualExposure.
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, new int[] {
                        CameraMetadata.CONTROL_AWB_MODE_AUTO,
                        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
                        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT});
        CameraXModule module = new CameraXModule(host.getCameraView());
        try {
            // The scale is fixed, so it answers before anything is bound.
            assertEquals(100, module.getMaxZoomLevel());

            module.open();
            assertTrue("CameraX should bind against the shadowed camera service",
                    FakeCameraXHost.awaitBind(module));
            assertNotNull(module.getLifecycle());
            exerciseNoRebindForNothing(module);
            exercisePreviewBufferAcrossAResize(host);

            // Capabilities come from the camera that was actually bound. The fake back camera
            // advertises a flash unit, and a front camera is registered alongside it.
            assertTrue("expected a flash unit", module.hasFlash());
            assertTrue("expected a front camera", module.hasFrontFacingCamera());
            assertFalse("the back camera is the default", module.isUsingFrontFacingCamera());
            assertFalse("nothing is recording yet", module.isRecording());

            // A capability the fake camera cannot answer reports unsupported rather than
            // throwing, which publishSnapshot used to do from inside a callback.
            assertTrue(module.isDynamicRangeSupported(CameraView.DynamicRange.SDR));
            assertFalse(module.isDynamicRangeSupported(CameraView.DynamicRange.HDR));
            assertTrue(module.isPhotoModeSupported(CameraView.PhotoMode.NONE));
            assertTrue("the library blurs the background itself where the camera cannot",
                    module.isPhotoModeSupported(CameraView.PhotoMode.BACKGROUND_BLUR));
            exerciseSlowMotionRefusal(module, host);

            // Pausing is a flag on this backend, for the reason recorded on pause().
            module.pause();
            FakeCameraXHost.idle();
            assertTrue(module.isPaused());
            module.resume();
            FakeCameraXHost.idle();
            assertFalse(module.isPaused());

            module.setLensFacing(CameraView.LensFacing.FRONT);
            assertTrue("expected a rebind on the front camera",
                    FakeCameraXHost.awaitBind(module));
            assertTrue(module.isUsingFrontFacingCamera());
            assertTrue("a front camera records no slow motion",
                    module.getSupportedSlowMotionFrameRates().isEmpty());

            exerciseControls(module);
            exerciseQueries(module);
            exerciseFrameEffectFallback(module);
            exercisePhotoMode(module);
            exerciseAnalysis(module);
            exerciseStillBesideAnalysis(module);
            exerciseFrameStreamThroughAnalysis(module);
            exerciseRebinds(module);
            exerciseUnchangedSettings(module);
            exerciseCapture(module);
            exerciseBurst(module);
            exerciseLensToggle(module);
            exercisePausedOperations(module);
            exerciseRecordingPause(module);

            exerciseResize(module, host);
            exerciseExposureAcrossARebind(module);
            exerciseProcessing(module);
            exerciseExposureLock(module);
            exerciseLongExposure(module);
            exerciseWhiteBalanceWithManualExposure(module);
            exerciseSubjectArea(module);
            exerciseColorSpace(module);
            exerciseCloseDuringAPicture(module, host);

            module.close();
            exerciseTextureOutlivesThePreviewSurface(module);
            FakeCameraXHost.idle();
            assertFalse("closing releases the bind", module.isCameraBoundForTesting());
            assertFalse("and a camera that is gone cannot be told where to look",
                    module.isFocusSupported());
        } finally {
            module.close();
            FakeCameraXHost.idle();
            host.release();
        }
        exerciseLateRecordingEnd(module, host);
        FakeCameraXHost.shutDownCameraX();
    }

    /**
     * Where the device lists an AAC encoder, the recorders CameraX is given ask for AAC sound,
     * and CameraX binds them: the camera opens, and the query whether a still can be taken beside
     * a recording binds a recorder that asks for AAC too.
     */
    @Test
    public void aRecorderThatAsksForAacBindsWhereTheDeviceEncodesIt() throws Exception {
        FakeCameraXHost.shutDownCameraX();
        FakeCameraXHost host = new FakeCameraXHost();
        FakeCameraXHost.addAacEncoder();
        CameraXModule module = new CameraXModule(host.getCameraView());
        try {
            assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC,
                    CameraXModule.newRecorderBuilder().build().getAudioMimeType());
            module.open();
            assertTrue("CameraX should bind against the shadowed camera service",
                    FakeCameraXHost.awaitBind(module));
            assertTrue("the fake camera can hold a preview, a recording and a still",
                    module.isSnapshotWhileRecordingSupported());
        } finally {
            module.close();
            FakeCameraXHost.idle();
            host.release();
            FakeCameraXHost.forgetEncoders();
            FakeCameraXHost.shutDownCameraX();
        }
    }

    /**
     * A close lets a picture past its shutter finish, keeping the still bound until it is in, and
     * fails one before its shutter at once. No frame comes out of this camera, so the picture's
     * state is set as the capture's callbacks set it, and its end is reported as theirs do.
     */
    /**
     * Once bound, the camera isn't bound again by the extensions becoming known when none is
     * wanted, nor by a layout settling at the size it was bound for. Each bind hands the camera,
     * for a moment, back to a view beside this one that it took the camera from.
     */
    private static void exerciseNoRebindForNothing(CameraXModule module) {
        long generation = ReflectionHelpers.getField(module, "mGeneration");

        assertTrue("the extensions should become known", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mExtensionsManager") != null));
        FakeCameraXHost.idle();
        module.onLayoutSettled();
        FakeCameraXHost.idle();

        assertEquals("bound again for nothing", generation,
                (long) ReflectionHelpers.getField(module, "mGeneration"));
        assertTrue(module.isCameraBoundForTesting());
    }

    /**
     * A closed camera's view keeps its texture until CameraX has released the preview surface on
     * it. A session CameraX was still configuring as the camera closed goes on with that surface,
     * and a texture released under it fails the session, which CameraX reports against the next
     * bind as a stream configuration error.
     */
    private static void exerciseTextureOutlivesThePreviewSurface(CameraXModule module) {
        AtomicBoolean released = new AtomicBoolean();

        module.runOnceClosed(() -> released.set(true));

        assertFalse("CameraX has not released the preview's surface yet", released.get());
        assertTrue("and the texture can go once it has", FakeCameraXHost.await(released::get));
    }

    private static void exerciseCloseDuringAPicture(CameraXModule module, FakeCameraXHost host)
            throws Exception {
        AtomicInteger failures = new AtomicInteger();
        host.getCameraView().setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onFailure() { failures.incrementAndGet(); }
        });
        File file = File.createTempFile("harness", ".jpg");
        file.deleteOnExit();
        assertTrue(FakeCameraXHost.awaitBind(module));

        // Past its shutter.
        long operation = startPicture(module, file, true /* exposed */);
        module.close();
        FakeCameraXHost.idle();
        assertTrue("the camera stays bound for the picture", module.isCameraBoundForTesting());
        assertEquals("nothing is reported before it is in", 0, failures.get());
        // A lens switch meanwhile waits for it too.
        boolean front = module.isUsingFrontFacingCamera();
        module.toggleCamera();
        FakeCameraXHost.idle();
        assertEquals(front, module.isUsingFrontFacingCamera());
        ReflectionHelpers.callInstanceMethod(module, "completePendingImage",
                ReflectionHelpers.ClassParameter.from(long.class, operation));
        FakeCameraXHost.idle();
        assertFalse("and goes once it is in", module.isCameraBoundForTesting());
        assertEquals("the switch waited for it", !front, module.isUsingFrontFacingCamera());

        // Past its shutter and never coming: given up on.
        module.open();
        assertTrue(FakeCameraXHost.awaitBind(module));
        startPicture(module, file, true /* exposed */);
        module.close();
        FakeCameraXHost.idle();
        assertTrue(module.isCameraBoundForTesting());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(
                ReflectionHelpers.<Long>getStaticField(ICameraModule.class,
                        "FINISH_PICTURE_TIMEOUT_MILLIS")));
        FakeCameraXHost.idle();
        assertEquals(1, failures.get());
        assertFalse(module.isCameraBoundForTesting());

        // Before its shutter: failed as the camera closes.
        module.open();
        assertTrue(FakeCameraXHost.awaitBind(module));
        startPicture(module, file, false /* exposed */);
        module.close();
        FakeCameraXHost.idle();
        assertEquals(2, failures.get());
        assertFalse(module.isCameraBoundForTesting());

        // The host leaving under a picture past its shutter waits for it too, since CameraX
        // aborts a capture whose lifecycle stops. Then the camera is suspended, and comes back
        // with the host.
        module.open();
        assertTrue(FakeCameraXHost.awaitBind(module));
        operation = startPicture(module, file, true /* exposed */);
        host.leave();
        assertTrue("the camera stays bound for the picture", module.isCameraBoundForTesting());
        ReflectionHelpers.callInstanceMethod(module, "completePendingImage",
                ReflectionHelpers.ClassParameter.from(long.class, operation));
        FakeCameraXHost.idle();
        assertFalse("and is suspended once it is in", module.isCameraBoundForTesting());
        assertEquals("the picture was not lost", 2, failures.get());
        host.comeBack();
        assertTrue("and binds again with the host", FakeCameraXHost.awaitBind(module));

        module.open();
        assertTrue(FakeCameraXHost.awaitBind(module));
    }

    /** Marks a picture as asked for, as takePicture does, and its shutter as fired or not. */
    private static long startPicture(CameraXModule module, File file, boolean exposed) {
        long operation = ReflectionHelpers.<Long>getField(module, "mImageOperationId") + 1;
        ReflectionHelpers.setField(module, "mImageOperationId", operation);
        ReflectionHelpers.setField(module, "mPendingImageFile", file);
        ReflectionHelpers.setField(module, "mPendingImageExposed", exposed);
        return operation;
    }

    /**
     * A camera CameraX records no slow motion on offers none, and a slow-motion recording asked of
     * it fails at once, before anything is unbound, leaving the camera as it was.
     */
    private static void exerciseSlowMotionRefusal(CameraXModule module, FakeCameraXHost host)
            throws Exception {
        assertTrue("the fake camera records no slow motion",
                module.getSupportedSlowMotionFrameRates().isEmpty());
        AtomicBoolean failed = new AtomicBoolean();
        host.getCameraView().setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}

            @Override public void onFailure() {
                failed.set(true);
            }
        });
        File video = File.createTempFile("slow-motion", ".mp4");
        video.deleteOnExit();
        module.setSlowMotionFrameRate(240);

        module.startRecording(video);
        FakeCameraXHost.idle();

        assertTrue("a rate the camera does not take fails the recording", failed.get());
        assertFalse(module.isRecording());
        assertTrue("and leaves the camera bound", module.isCameraBoundForTesting());
        assertFalse("no picture is offered beside slow motion",
                module.isSnapshotWhileRecordingSupported());
        module.setSlowMotionFrameRate(0);
        host.getCameraView().setOnVideoCapturedListener(null);
    }

    /**
     * A recording's end can arrive after its host is gone, because a close stops the recording
     * rather than waiting for it. The caller still hears how it ended, and the module stays
     * destroyed: its lifecycle throws rather than leave DESTROYED, on the main thread.
     */
    private static void exerciseLateRecordingEnd(CameraXModule module, FakeCameraXHost host)
            throws Exception {
        assertEquals("releasing the host destroys the module",
                Lifecycle.State.DESTROYED, module.getLifecycle().getCurrentState());
        AtomicBoolean heard = new AtomicBoolean();
        host.getCameraView().setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}

            @Override public void onFailure() {
                heard.set(true);
            }
        });
        File video = File.createTempFile("harness", ".mp4");
        video.deleteOnExit();

        module.onRecordingFinalized(video, new CameraError.Unknown("test"));
        FakeCameraXHost.idle();

        assertTrue("the caller hears how the recording ended", heard.get());
        assertEquals(Lifecycle.State.DESTROYED, module.getLifecycle().getCurrentState());
    }

    /**
     * Pausing reaches CameraX's recording, once each way however often it is asked, and with no
     * recording there is nothing to pause. No recording can start here (see the class comment),
     * so a stand-in takes the place of CameraX's. The camera's motion leaves the pause out as
     * CameraX's Recorder leaves out its frames: all of it.
     */
    private static void exerciseRecordingPause(CameraXModule module) {
        assertTrue("CameraX pauses on every API level it runs on",
                module.isRecordingPauseSupported());
        module.pauseRecording();
        assertFalse("nothing is recording to pause", module.isRecordingPaused());

        Recording recording = mock(Recording.class);
        ReflectionHelpers.setField(module, "mVideoRecording", recording);
        MotionRecorderAccess.startRecordingMotion(module);
        try {
            long before = SystemClock.elapsedRealtimeNanos();
            MotionRecorderAccess.read(module, before);
            ShadowSystemClock.advanceBy(Duration.ofMillis(10));
            long paused = SystemClock.elapsedRealtimeNanos();
            module.pauseRecording();
            module.pauseRecording();
            verify(recording, times(1)).pause();
            assertTrue(module.isRecordingPaused());
            ShadowSystemClock.advanceBy(Duration.ofMillis(200));
            MotionRecorderAccess.read(module, paused + 100_000_000L);

            long resumed = SystemClock.elapsedRealtimeNanos();
            module.resumeRecording();
            module.resumeRecording();
            verify(recording, times(1)).resume();
            assertFalse(module.isRecordingPaused());
            MotionRecorderAccess.read(module, resumed + 50_000_000L);
            assertArrayEquals(new long[] {before, paused + 50_000_000L},
                    MotionRecorderAccess.takeReadingTimes(module));
        } finally {
            ReflectionHelpers.setField(module, "mVideoRecording", null);
            ReflectionHelpers.callInstanceMethod(module, "publishSnapshot");
        }
        assertFalse(module.isRecording());

        // A time-lapse pauses its schedule, not its encoder, which would take the time paused
        // off frames stamped on the compressed schedule and put them behind the ones before.
        module.setTimeLapseSpeed(10);
        assertTrue("the next recording is a time-lapse, which pauses",
                module.isRecordingPauseSupported());
        module.setTimeLapseSpeed(1);
        MediaRecorder encoder = mock(MediaRecorder.class);
        TimeLapse schedule = new TimeLapse(10, 30);
        Object timeLapse = ReflectionHelpers.callConstructor(TimeLapseRecording.class,
                ReflectionHelpers.ClassParameter.from(MediaRecorder.class, encoder),
                ReflectionHelpers.ClassParameter.from(Surface.class, mock(Surface.class)),
                ReflectionHelpers.ClassParameter.from(File.class, new File("a.mp4")),
                ReflectionHelpers.ClassParameter.from(Size.class, new Size(1080, 1920)),
                ReflectionHelpers.ClassParameter.from(TimeLapse.class, schedule),
                ReflectionHelpers.ClassParameter.from(int.class, 10),
                ReflectionHelpers.ClassParameter.from(TimeLapseRecording.Listener.class,
                        mock(TimeLapseRecording.Listener.class)));
        ReflectionHelpers.setField(module, "mOwnTimeLapse", timeLapse);
        ReflectionHelpers.setField(module, "mTimeLapse", schedule);
        try {
            assertTrue(module.isRecordingPauseSupported());
            module.pauseRecording();
            verify(encoder, never()).pause();
            assertTrue(module.isRecordingPaused());
            assertTrue("the schedule is paused",
                    ReflectionHelpers.<Boolean>getField(schedule, "mPaused"));
            module.resumeRecording();
            verify(encoder, never()).resume();
            assertFalse(module.isRecordingPaused());
            assertFalse(ReflectionHelpers.<Boolean>getField(schedule, "mPaused"));
        } finally {
            ReflectionHelpers.setField(module, "mOwnTimeLapse", null);
            ReflectionHelpers.setField(module, "mTimeLapse", null);
            ReflectionHelpers.callInstanceMethod(module, "publishSnapshot");
        }
        assertTrue(module.isRecordingPauseSupported());
    }

    /**
     * A resize leaves the preview's buffers at the resolution CameraX asked for, rather than the
     * view's size TextureView resets them to. CameraX reads that size when it configures the
     * session, so a resize as the camera opens would otherwise decide the preview stream's size.
     */
    private static void exercisePreviewBufferAcrossAResize(FakeCameraXHost host) {
        SurfaceTexture texture = host.getCameraView().getSurfaceTexture();
        assertTrue("the preview's surface request sizes its buffers", FakeCameraXHost.await(
                () -> ShadowFrameSurfaceTexture.bufferSizeOf(texture) != null));
        Size requested = ShadowFrameSurfaceTexture.bufferSizeOf(texture);
        // No output is this size, so buffers at it can only come from the resize.
        Size resized = new Size(1037, 1871);

        TextureViewResizes.resize(host.getCameraView(), texture, resized);

        assertEquals(requested, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }

    /**
     * A resize re-aims the preview without rebinding, and rebinds once the size has settled.
     *
     * <p>CameraX is the one backend for which a new size means new use cases, which means a
     * capture session torn down and configured again. That is why the two halves of a layout
     * change are separate calls: a run of layout passes - a rotation, a foldable opening, a
     * Compose layout arriving at its answer - costs a transform each and one rebind at the end.
     * </p>
     */
    private static void exerciseResize(CameraXModule module, FakeCameraXHost host) {
        host.getCameraView().layout(0, 0, 540, 1920);

        module.onLayoutChanged();
        FakeCameraXHost.idle();
        assertTrue("re-aiming the preview must not cost the bind",
                module.isCameraBoundForTesting());

        module.onLayoutSettled();
        assertTrue("and the settled size has to be bound for", FakeCameraXHost.awaitBind(module));

        // Settling again at the same size has nothing to do, which is what keeps a layout pass
        // that changed nothing from costing a session.
        module.onLayoutSettled();
        FakeCameraXHost.idle();
        assertTrue(module.isCameraBoundForTesting());
    }

    /**
     * Every control the backend exposes, against a camera that supports almost none of them.
     *
     * <p>The interesting property is that an unsupported request is declined and the previous
     * value kept, rather than throwing or being silently accepted and then ignored.</p>
     */
    private static void exerciseControls(CameraXModule module) {
        // The fake camera crops to 4x at most, and has no lens but its own to stop at.
        assertEquals(1f, module.getMinZoomRatio(), 0f);
        assertEquals(4f, module.getMaxZoomRatio(), 0f);
        assertArrayEquals(new float[] {1f}, module.getZoomPresets(), 0f);

        // A ratio is reported as soon as it is asked for, held to the range, as it is on the
        // other backends.
        module.setZoomRatio(2f);
        FakeCameraXHost.idle();
        assertEquals(2f, module.getZoomRatio(), 0f);

        module.setZoomRatio(40f);
        FakeCameraXHost.idle();
        assertEquals("held to the top of the range", 4f, module.getZoomRatio(), 0f);

        // And a level is a position on a log scale across that range.
        module.setZoomLevel(50);
        FakeCameraXHost.idle();
        assertEquals(2f, module.getZoomRatio(), 0.0001f);
        assertEquals(50, module.getZoomLevel());

        module.setZoomLevel(-100);
        FakeCameraXHost.idle();
        assertEquals(1f, module.getZoomRatio(), 0f);

        for (CameraView.Flash flash : CameraView.Flash.values()) {
            module.setFlash(flash);
            FakeCameraXHost.idle();
            assertEquals(flash, module.getFlash());
        }

        // Declined, because the front camera reports no usable exposure range.
        assertFalse(module.isExposureCompensationSupported());
        module.setExposureCompensation(3);
        FakeCameraXHost.idle();
        assertEquals("an unsupported exposure request is declined",
                0, module.getExposureCompensation());

        // Declined, because it reports no support, and the request must not stick.
        assertFalse(module.isLowLightBoostSupported());
        module.setLowLightBoostEnabled(true);
        FakeCameraXHost.idle();
        assertFalse(module.isLowLightBoostEnabled());

        assertFalse(module.isStabilizationSupported());
        module.setStabilizationEnabled(true);
        FakeCameraXHost.idle();
        assertFalse(module.isStabilizationEnabled());

        FakeCameraXHost.idle();

        // HDR is refused for the same reason, leaving the range at SDR.
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        FakeCameraXHost.idle();
        assertEquals(CameraView.DynamicRange.SDR, module.getDynamicRange());

        // Log is never offered here: CameraX's effects hand the library SDR frames.
        assertFalse(module.isDynamicRangeSupported(CameraView.DynamicRange.LOG));
        module.setDynamicRange(CameraView.DynamicRange.LOG);
        FakeCameraXHost.idle();
        assertEquals(CameraView.DynamicRange.SDR, module.getDynamicRange());

        // And so are Ultra HDR and RAW, leaving pictures as JPEG.
        for (CameraView.PictureFormat format : new CameraView.PictureFormat[] {
                CameraView.PictureFormat.ULTRA_HDR, CameraView.PictureFormat.RAW,
                CameraView.PictureFormat.RAW_JPEG}) {
            assertFalse(format.name(), module.isPictureFormatSupported(format));
            module.setPictureFormat(format);
            FakeCameraXHost.idle();
            assertEquals(CameraView.PictureFormat.JPEG, module.getPictureFormat());
        }

        // CameraX flips a front recording itself, so the file matches the preview.
        assertTrue(module.isFrontVideoMirrored());

        // Whether this camera will take a focus area at all, which is what an app asks before
        // offering the gesture. The answer depends on the bound camera, so asking is a question
        // put to it rather than a constant - and must not disturb what is bound.
        module.isFocusSupported();
        module.focus(new Rect(-100, -100, 100, 100), new Rect(-200, -200, 200, 200));
        FakeCameraXHost.idle();
        assertTrue("asking about focus must not cost the bind", module.isCameraBoundForTesting());
    }

    /**
     * Barcode analysis declines rather than crashing when ML Kit is not there.
     *
     * <p>ML Kit initializes itself from a manifest provider and gets its detector from Play
     * services, neither of which a unit test has, so the scanning client cannot be built here.
     * That is the interesting case: the request is refused through the return value, which sends
     * CameraView on to the shared scanner, rather than throwing out of a task posted to the main
     * thread where it would take the app down.</p>
     */
    private static void exerciseAnalysis(CameraXModule module) {
        assertFalse("without ML Kit the request has to be declined, not thrown",
                module.startBarcodeScanner(barcodes -> {}, Barcode.Format.QR_CODE));
        assertFalse("and so does text recognition",
                module.startTextRecognizer(text -> {}, TextRecognizer.SCRIPT_LATIN));
        module.stopTextRecognizer();
        // The segmenter declines too, and says it is unavailable rather than blaming the device.
        ShadowLog.clear();
        assertFalse("and so does the segmenter", module.startSegmentation(mask -> {}));
        SegmenterUnavailableTest.assertReportedUnavailable();
        module.stopSegmentation();

        // And a stop that matches a start that never happened is harmless.
        module.stopBarcodeScanner();
        FakeCameraXHost.idle();
        assertTrue("declining must leave the bind alone", module.isCameraBoundForTesting());
    }

    /**
     * Analysis is bound beside the still, so a picture can be taken while frames are analyzed -
     * which is what background replacement and barcode scanning do. The still used to give its
     * slot up to the analysis, and every picture taken during either failed.
     */
    private static void exerciseStillBesideAnalysis(CameraXModule module) {
        RecordingAnalyzer analyzer = new RecordingAnalyzer();
        ReflectionHelpers.callInstanceMethod(module, "startFrameAnalyzerOnMainThread",
                ReflectionHelpers.ClassParameter.from(CameraXFrameAnalyzer.class, analyzer),
                ReflectionHelpers.ClassParameter.from(String.class, "Harness"));
        assertTrue("analysis has to rebind", FakeCameraXHost.awaitBind(module));
        ImageAnalysis analysis = ReflectionHelpers.getField(module, "mImageAnalysis");
        assertNotNull("frames are analyzed", analysis);
        ResolutionSelector selector = analysis.getResolutionSelector();
        assertEquals("at no more than the analyzer asked for", RecordingAnalyzer.MAX_SIZE,
                selector.getResolutionStrategy().getBoundSize());
        assertNotNull("and a picture can be taken beside them",
                ReflectionHelpers.getField(module, "mImageCapture"));
        assertEquals("the analyzer is told whether its lens is shown mirrored",
                Boolean.valueOf(module.isUsingFrontFacingCamera()), analyzer.mirrored);

        // A lens switch rebinds with the same analyzer, which has to hear about the new lens.
        module.toggleCamera();
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertEquals(Boolean.valueOf(module.isUsingFrontFacingCamera()), analyzer.mirrored);
        module.toggleCamera();
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertEquals(Boolean.valueOf(module.isUsingFrontFacingCamera()), analyzer.mirrored);

        module.stopSegmentation();
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertTrue("stopping closes the analyzer", analyzer.closed);
        assertNull(ReflectionHelpers.getField(module, "mImageAnalysis"));
        assertNotNull(ReflectionHelpers.getField(module, "mImageCapture"));
    }

    /**
     * A frame stream is read by CameraX's own analysis rather than bound as a second Preview, so
     * a recording can run beside it without CameraX drawing its frames through GL - which is also
     * why this harness, which has no GL, can bind it at all. A frame CameraX analyzes reaches the
     * stream's analyzer labelled as the stream's surface would label it: the sensor's rotation,
     * and whether the lens is mirrored. A lens switch rebinds the analysis for the new lens, and
     * closing the stream lets it go.
     */
    private static void exerciseFrameStreamThroughAnalysis(CameraXModule module) throws Exception {
        assertTrue("the harness starts on the front camera", module.isUsingFrontFacingCamera());
        List<FrameStream.Frame> frames = new ArrayList<>();
        FrameStream stream = FrameStream.forLibrary(module.getCanvas(),
                new FrameStream.Params().setMaxSize(new Size(640, 480)), frame -> {
                    synchronized (frames) {
                        frames.add(frame);
                        frames.notifyAll();
                    }
                });
        stream.start();
        try {
            assertTrue("the stream's analysis has to bind", FakeCameraXHost.await(() ->
                    ReflectionHelpers.getField(module, "mStreamAnalysis") != null
                            && module.isCameraBoundForTesting()));
            assertNotNull("a still is bound beside it",
                    ReflectionHelpers.getField(module, "mImageCapture"));
            Map<?, ?> streamPreviews =
                    ReflectionHelpers.getField(module, "mBoundStreamPreviews");
            assertTrue("and nothing is bound as a second Preview", streamPreviews.isEmpty());

            FrameStream.Frame front = analyzeOne(frames);
            assertEquals("the front sensor's rotation", 270, front.getRotationDegrees());
            assertTrue("a front camera's frames are mirrored", front.isMirrored());
            // The cap picks the size as it does for a stream's Preview: the largest in the view's
            // shape within it, or else the smallest above it. The view is 16:9, and the fake
            // camera's smallest 16:9 size is 1280x720.
            assertEquals("the size the stream's cap picks",
                    new Size(1280, 720), new Size(front.getWidth(), front.getHeight()));

            Object before = ReflectionHelpers.getField(module, "mStreamAnalysis");
            module.toggleCamera();
            assertTrue("the analysis rebinds for the new lens", FakeCameraXHost.await(() -> {
                Object after = ReflectionHelpers.getField(module, "mStreamAnalysis");
                return after != null && after != before && module.isCameraBoundForTesting();
            }));
            FrameStream.Frame back = analyzeOne(frames);
            assertEquals("the back sensor's rotation", 90, back.getRotationDegrees());
            assertFalse(back.isMirrored());
            module.toggleCamera();
            assertTrue(FakeCameraXHost.awaitBind(module));
            assertTrue(module.isUsingFrontFacingCamera());
        } finally {
            stream.close();
        }
        assertTrue("closing the stream lets its analysis go", FakeCameraXHost.await(() ->
                ReflectionHelpers.getField(module, "mStreamAnalysis") == null));
        assertTrue("and the camera stays bound", module.isCameraBoundForTesting());
    }

    /**
     * Hands CameraX's analysis reader a frame and waits for the stream's analyzer to have it.
     * Offered until one lands, since CameraX sends one frame at a time and drops any that arrive
     * while the last is still with the stream.
     */
    private static FrameStream.Frame analyzeOne(List<FrameStream.Frame> frames)
            throws InterruptedException {
        int seen;
        synchronized (frames) {
            seen = frames.size();
        }
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
        while (System.currentTimeMillis() < deadline) {
            ImageReader reader = ShadowInjectableImageReader.latestReader(ImageFormat.YUV_420_888);
            if (reader != null) {
                ShadowInjectableImageReader.offerImage(
                        reader, FakeImage.yuv(reader.getWidth(), reader.getHeight()));
            }
            FakeCameraXHost.idle();
            synchronized (frames) {
                if (frames.size() > seen) {
                    return frames.get(frames.size() - 1);
                }
                frames.wait(50);
            }
        }
        throw new AssertionError("no frame reached the stream through CameraX's analysis");
    }

    /** An analyzer that drops every frame and remembers what it was told. */
    private static final class RecordingAnalyzer implements CameraXFrameAnalyzer {
        /** The largest frame it asks for. */
        static final Size MAX_SIZE = new Size(640, 640);
        /** Whether it has been closed. */
        volatile boolean closed;
        /** What it was last told about mirroring, or null before it was told anything. */
        volatile Boolean mirrored;

        @Override
        public void setMirrored(boolean mirrored) {
            this.mirrored = mirrored;
        }

        @Override
        public void analyze(@NonNull ImageProxy image) {
            image.close();
        }

        @Override
        public Size getMaxSize() {
            return MAX_SIZE;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /**
     * A capture that cannot succeed is reported, not dropped.
     *
     * <p>There is no pipeline behind this camera to produce a JPEG, so the capture fails - which
     * is the interesting half: a caller waiting on a callback has to hear something, and a second
     * request arriving while the first is outstanding has to be refused rather than overwriting
     * the file the first will write to.</p>
     */
    private static void exerciseCapture(CameraXModule module) throws Exception {
        File file = File.createTempFile("harness", ".jpg");
        file.deleteOnExit();
        // With the permission held and no fix known. This backend reads the location on the main
        // thread, so a capture that asked for a fix here would hold the main thread waiting.
        Context context = RuntimeEnvironment.getApplication();
        FakeLocation.addProviders(context);
        FakeLocation.grantFine(context);

        module.takePicture(file);
        FakeCameraXHost.idle();

        assertEquals("a capture asks for no fix of its own", 0, FakeLocation.listeners(context));
        // Whether it failed yet or is still in flight, the camera has to still be usable.
        assertTrue("a capture must not cost the binding",
                FakeCameraXHost.awaitBind(module));
    }



    /**
     * A burst against a camera with no pipeline behind it. The pictures fail, and what is checked
     * is that the burst still finishes, with the flash given back and the camera still bound.
     */
    private static void exerciseBurst(CameraXModule module) throws Exception {
        File directory = File.createTempFile("harness", "");
        assertTrue(directory.delete() && directory.mkdirs());
        int[] finishes = {0};
        Burst burst = new Burst(directory, "harness", 10, new Burst.Callback() {
            @Override public void onPictureTaken(@NonNull File file) {}
            @Override public void onBurstFinished() { finishes[0]++; }
        });
        module.setFlash(CameraView.Flash.ON);
        // The picture from exerciseCapture may still be in flight, and a burst waits for it, so
        // it is given the time this camera allows a picture before it is failed.
        ShadowLooper.idleMainLooper(20, TimeUnit.SECONDS);
        assertTrue(FakeCameraXHost.awaitBind(module));

        module.startBurst(burst);
        assertFalse("the camera should take the burst on", burst.isFinished());
        assertEquals("a burst never fires the flash",
                ImageCapture.FLASH_MODE_OFF, module.imageCaptureFlashModeForTesting());
        module.setFlash(CameraView.Flash.AUTO);
        assertEquals("a flash asked for during a burst waits for it to finish",
                ImageCapture.FLASH_MODE_OFF, module.imageCaptureFlashModeForTesting());
        FakeCameraXHost.idle();
        Burst second = new Burst(directory, "second", 3, new Burst.Callback() {
            @Override public void onPictureTaken(@NonNull File file) {}
            @Override public void onBurstFinished() {}
        });
        module.startBurst(second);
        FakeCameraXHost.idle();
        assertTrue("only one burst runs at a time", second.isFinished());

        burst.end();
        for (int attempt = 0; attempt < 100 && !burst.isFinished(); attempt++) {
            FakeCameraXHost.idle();
            Thread.sleep(20);
        }
        if (!burst.isFinished()) {
            // A capture this camera never answers is what the burst's own timeout is for.
            ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS);
        }

        assertTrue("a burst has to finish", burst.isFinished());
        assertEquals(1, finishes[0]);
        assertEquals("and the flash last asked for comes back once it is over",
                ImageCapture.FLASH_MODE_AUTO, module.imageCaptureFlashModeForTesting());
        module.setFlash(CameraView.Flash.OFF);
        assertTrue("a burst must not cost the binding", FakeCameraXHost.awaitBind(module));
    }

    /**
     * Everything the backend can be asked about the camera it bound.
     *
     * <p>Queries rather than commands, so the property under test is that each one answers from
     * the camera that was actually bound instead of guessing or throwing - which is what a
     * capability query did before it learned to decline.</p>
     */
    private static void exerciseQueries(CameraXModule module) {
        assertTrue("a bound camera is a ready camera", module.isCameraReady());

        assertTrue("the fake camera publishes a zoom range", module.isZoomSupported());

        // An exposure range that only goes one way counts as none, so the bounds collapse rather
        // than coming back as something a caller could act on.
        assertEquals("no usable exposure range means no room above zero",
                0, module.getMaxExposureCompensation());
        assertEquals("and none below", 0, module.getMinExposureCompensation());
        assertEquals("nor a step, although the camera publishes one",
                0f, module.getExposureCompensationStep(), 0f);

        int orientation = module.getRelativeCameraOrientation();
        assertTrue("a camera orientation is one of four right angles: " + orientation,
                orientation == 0 || orientation == 90 || orientation == 180 || orientation == 270);

        // Answered before any recording starts, as Camera2 answers it: an app asks to decide
        // whether to show a snapshot button while recording. It used to say no until a
        // recording had started.
        assertTrue("the fake camera can hold a preview, a recording and a still",
                module.isSnapshotWhileRecordingSupported());

        // A camera that does not publish that it cannot hold its exposure is asked to, so a
        // sweep's metadata says it was held.
        assertTrue(module.canLockExposure());

        // This backend has somewhere to put a processor between the camera and its outputs, which
        // is what the probe answers. Whether one can actually be bound here is a different
        // question, and the answer is no for the reason recorded on this class.
        assertTrue("the CameraX backend offers frame effects", module.isFrameEffectSupported());

        // The contract is that the return value says whether the camera is now in the state that
        // was asked for, so it has to agree with what the camera says it can do - and turning it
        // off has to succeed either way, since a camera that cannot track faces is already not
        // tracking any.
        boolean tracksFaces = module.isFaceDetectionSupported();
        assertEquals("starting face detection must agree with what the camera can do",
                tracksFaces, module.setFaceDetectionEnabled(true));
        FakeCameraXHost.idle();
        assertTrue("stopping face detection always succeeds",
                module.setFaceDetectionEnabled(false));
        FakeCameraXHost.idle();

        // The torch is plain state the camera can hold, and no light exists to turn on here.
        module.setTorchEnabled(true);
        FakeCameraXHost.idle();
        module.setTorchEnabled(false);
        FakeCameraXHost.idle();
    }

    /**
     * What can honestly be asserted about effects without a GPU, which is less than it looks.
     *
     * <p>Binding an effect on a live camera cannot be exercised here. CameraX routes an effect
     * through its own GL machinery and its stream-sharing adapter, and in a JVM both come apart:
     * {@code GLUtils}'s static initializer throws on a null {@code EGL_NO_SURFACE}, and once a
     * bind has failed part way through, the use cases it touched stay attached to a virtual
     * camera that no later bind can replace. Neither is the library's behaviour and neither
     * happens on a device - on a Pixel 7 Pro the same path produces a photograph.</p>
     *
     * <p>So this asserts the parts that are the library's own: the probe answers before anything
     * has failed, and the renderer a caller sets is the renderer it gets back. That the frames
     * actually reach the saved file is proven on hardware, by {@code FrameEffectDeviceTest},
     * which is the only place it can be.</p>
     */
    private static void exerciseFrameEffectFallback(CameraXModule module) {
        assertTrue("effects are offered until GL has actually failed",
                module.isFrameEffectSupported());
        assertNull("no renderer until a caller sets one", module.getFrameRenderer());
        assertNull("nor a texture provider", module.getCameraTextureProvider());
    }

    /**
     * While a photo mode is on the still is a JPEG with the flash off, and the camera's own mode
     * is named to CameraX as its extension. The view is not open, so the library's blur does not
     * start, and nothing here needs GL. The library's night is on as the camera's would be.
     */
    private static void exercisePhotoMode(CameraXModule module) throws Exception {
        assertEquals(ExtensionMode.BOKEH,
                CameraXModule.toExtensionMode(CameraView.PhotoMode.BACKGROUND_BLUR));
        assertEquals(ExtensionMode.HDR, CameraXModule.toExtensionMode(CameraView.PhotoMode.HDR));
        assertEquals(ExtensionMode.NIGHT,
                CameraXModule.toExtensionMode(CameraView.PhotoMode.NIGHT));
        assertEquals(ExtensionMode.FACE_RETOUCH,
                CameraXModule.toExtensionMode(CameraView.PhotoMode.FACE_RETOUCH));
        assertEquals(ExtensionMode.AUTO, CameraXModule.toExtensionMode(CameraView.PhotoMode.AUTO));
        assertEquals(ExtensionMode.NONE, CameraXModule.toExtensionMode(CameraView.PhotoMode.NONE));

        module.setFlash(CameraView.Flash.ON);
        module.setPhotoMode(CameraView.PhotoMode.BACKGROUND_BLUR);
        assertTrue("a new mode rebinds", FakeCameraXHost.awaitBind(module));
        assertEquals(ImageCapture.FLASH_MODE_OFF, boundImageCapture(module).getFlashMode());
        assertFalse(module.isPictureFormatSupported(CameraView.PictureFormat.RAW));
        assertTrue(module.isPictureFormatSupported(CameraView.PictureFormat.JPEG));

        // The fake camera has no modes of its own, so each is the library's, on any lens.
        for (int photoMode = CameraView.PhotoMode.NONE; photoMode <= CameraView.PhotoMode.AUTO;
                photoMode++) {
            assertTrue("mode " + photoMode, module.isPhotoModeSupported(photoMode));
        }
        module.setPhotoMode(CameraView.PhotoMode.NIGHT);
        assertTrue("the library's night rebinds too", FakeCameraXHost.awaitBind(module));
        assertEquals(ImageCapture.FLASH_MODE_OFF, boundImageCapture(module).getFlashMode());
        assertFalse(module.isPictureFormatSupported(CameraView.PictureFormat.RAW));

        module.setPhotoMode(CameraView.PhotoMode.NONE);
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertEquals("the flash is back once the mode is off",
                ImageCapture.FLASH_MODE_ON, boundImageCapture(module).getFlashMode());
        module.setFlash(CameraView.Flash.AUTO);
        FakeCameraXHost.idle();
    }

    /** The still use case the module last bound, which it keeps private. */
    private static ImageCapture boundImageCapture(CameraXModule module) throws Exception {
        Field field = CameraXModule.class.getDeclaredField("mImageCapture");
        field.setAccessible(true);
        ImageCapture imageCapture = (ImageCapture) field.get(module);
        assertNotNull("expected a still use case", imageCapture);
        return imageCapture;
    }

    /** Toggling is the shorthand an app's flip button calls, and it has to rebind. */
    private static void exerciseLensToggle(CameraXModule module) {
        boolean wasFront = module.isUsingFrontFacingCamera();

        module.toggleCamera();
        assertTrue("a toggle has to rebind", FakeCameraXHost.awaitBind(module));
        assertEquals("a toggle swaps the lens", !wasFront, module.isUsingFrontFacingCamera());

        module.toggleCamera();
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertEquals("and twice is where it started",
                wasFront, module.isUsingFrontFacingCamera());
    }

    /** Nothing that needs the camera may run while it is paused. */
    private static void exercisePausedOperations(CameraXModule module) throws Exception {
        module.pause();
        FakeCameraXHost.idle();
        assertTrue(module.isPaused());

        File file = File.createTempFile("harness", ".jpg");
        file.deleteOnExit();
        module.takePicture(file);
        module.stopRecording();
        FakeCameraXHost.idle();
        assertFalse("a paused camera is not recording", module.isRecording());

        module.resume();
        FakeCameraXHost.idle();
        assertFalse(module.isPaused());
        assertTrue("and it comes back", FakeCameraXHost.awaitBind(module));
    }

    /**
     * An exposure index set just before a rebind is still applied after it.
     *
     * <p>The camera confirms an index through a later capture result, and the rebind cancels the
     * request before that arrives. This camera never confirms one at all, since no results are
     * delivered, which makes the cancellation certain rather than a race.</p>
     */
    private static void exerciseExposureAcrossARebind(CameraXModule module) throws Exception {
        module.setLensFacing(CameraView.LensFacing.BACK);
        assertTrue(FakeCameraXHost.awaitBind(module));
        // Awaited as well: under a loaded build this read as unsupported straight after the
        // bind, and that run left no log to say why.
        assertTrue("the back camera publishes a range",
                FakeCameraXHost.await(module::isExposureCompensationSupported));
        assertEquals(-12, module.getMinExposureCompensation());
        assertEquals(12, module.getMaxExposureCompensation());
        assertEquals("and a step of its own", 1 / 6f, module.getExposureCompensationStep(), 1e-6f);

        module.setExposureCompensation(3);
        settle();
        // Called on the main thread, so the old binding is gone by the time this returns, and
        // every repeating request after this point comes from the new one.
        int beforeRebind = ShadowCallbackCameraCaptureSession.getRepeatingRequests().size();
        module.setQuality(module.getQuality() == CameraView.Quality.LOW
                ? CameraView.Quality.HIGH : CameraView.Quality.LOW);
        assertTrue(FakeCameraXHost.awaitBind(module));

        Integer applied = null;
        for (int attempt = 0; attempt < 100 && !Integer.valueOf(3).equals(applied); attempt++) {
            settle();
            List<CaptureRequest> requests =
                    ShadowCallbackCameraCaptureSession.getRepeatingRequests();
            applied = requests.size() <= beforeRebind ? null : requests.get(requests.size() - 1)
                    .get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
        }
        assertEquals("the rebind lost the exposure index", Integer.valueOf(3), applied);
    }

    /**
     * Noise reduction, sharpening and a picked optical stabilization reach the repeating request
     * through Camera2 interop, on the back camera, which lists them. A level it lacks is refused
     * while it is open, and AUTO asks for nothing again.
     */
    private static void exerciseProcessing(CameraXModule module) throws Exception {
        assertFalse("exerciseExposureAcrossARebind leaves the back camera",
                module.isUsingFrontFacingCamera());
        assertTrue("the back camera lists every level", FakeCameraXHost.await(() ->
                module.getSupportedNoiseReductions().size() == 4));
        assertEquals(EnumSet.allOf(CameraView.ProcessingLevel.class),
                module.getSupportedSharpenings());
        assertTrue(module.getSupportedStabilizationModes()
                .contains(CameraView.StabilizationMode.OPTICAL));

        module.setNoiseReduction(CameraView.ProcessingLevel.OFF);
        module.setSharpening(CameraView.ProcessingLevel.HIGH_QUALITY);
        module.setStabilizationMode(CameraView.StabilizationMode.OPTICAL);
        assertTrue(FakeCameraXHost.awaitBind(module));
        CaptureRequest request = awaitRepeating(r -> Integer.valueOf(
                CaptureRequest.NOISE_REDUCTION_MODE_OFF).equals(
                r.get(CaptureRequest.NOISE_REDUCTION_MODE)));
        assertNotNull("the noise reduction never reached the camera", request);
        assertEquals(Integer.valueOf(CaptureRequest.EDGE_MODE_HIGH_QUALITY),
                request.get(CaptureRequest.EDGE_MODE));
        assertEquals(Integer.valueOf(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON),
                request.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
        assertTrue(module.isStabilizationEnabled());

        module.setNoiseReduction(CameraView.ProcessingLevel.AUTO);
        module.setSharpening(CameraView.ProcessingLevel.AUTO);
        module.setStabilizationEnabled(false);
        assertTrue(FakeCameraXHost.awaitBind(module));
        request = awaitRepeating(r -> r.get(CaptureRequest.NOISE_REDUCTION_MODE) == null);
        assertNotNull("AUTO should leave CameraX's own noise reduction", request);
        assertNull(request.get(CaptureRequest.EDGE_MODE));
        assertNull(request.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
        assertEquals(CameraView.StabilizationMode.OFF, module.getStabilizationMode());
    }

    /** The latest repeating request once one matches, or null if none does within a while. */
    @Nullable
    private static CaptureRequest awaitRepeating(
            Predicate<CaptureRequest> matches) throws InterruptedException {
        for (int attempt = 0; attempt < 100; attempt++) {
            settle();
            List<CaptureRequest> requests =
                    ShadowCallbackCameraCaptureSession.getRepeatingRequests();
            if (!requests.isEmpty() && matches.test(requests.get(requests.size() - 1))) {
                return requests.get(requests.size() - 1);
            }
        }
        return null;
    }

    /**
     * Holding exposure and white balance reaches every repeating request, through Camera2
     * interop, survives a rebind, and lets go again.
     */
    /**
     * A followed subject's area is a focus and metering action the camera keeps until told
     * otherwise. Each is a focus search, so one that arrives while the last is still running waits
     * for it, newest only; letting the subject go cancels what is held.
     */
    private static void exerciseSubjectArea(CameraXModule module) {
        boolean supported = module.isSubjectTrackingSupported();
        assertTrue("asking must not cost the bind", module.isCameraBoundForTesting());

        Rect first = new Rect(-300, -300, -100, -100);
        Rect second = new Rect(100, 100, 300, 300);
        Rect third = new Rect(200, 200, 400, 400);
        module.setSubjectArea(first);
        module.setSubjectArea(second);
        module.setSubjectArea(third);
        if (supported) {
            assertTrue(ReflectionHelpers.<Boolean>getField(module, "mSubjectAreaActive"));
            if (ReflectionHelpers.<Boolean>getField(module, "mSubjectActionRunning")) {
                assertEquals("only the newest area waits", third,
                        ReflectionHelpers.getField(module, "mPendingSubjectArea"));
            }
        }

        module.setSubjectArea(null);
        FakeCameraXHost.idle();
        assertFalse("nothing is held once the subject goes",
                ReflectionHelpers.<Boolean>getField(module, "mSubjectAreaActive"));
        assertNull(ReflectionHelpers.getField(module, "mPendingSubjectArea"));
        assertTrue(module.isCameraBoundForTesting());
    }

    private static void exerciseExposureLock(CameraXModule module) throws Exception {
        module.setExposureLocked(true);
        assertTrue(module.isExposureLocked());
        // A bound camera has a moment to settle before a hold keeps what it reached.
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(2));
        assertEquals("held", Boolean.TRUE, awaitLock(module, Boolean.TRUE));
        module.setQuality(module.getQuality() == CameraView.Quality.LOW
                ? CameraView.Quality.HIGH : CameraView.Quality.LOW);
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertEquals("held across a rebind of the same lens, without settling again",
                Boolean.TRUE, awaitLock(module, Boolean.TRUE));
        module.setExposureLocked(false);
        assertFalse(module.isExposureLocked());
        assertEquals("let go", Boolean.FALSE, awaitLock(module, Boolean.FALSE));
    }

    /**
     * Display P3 reaches the camera's session, as it does on the camera2 backend, and only on a
     * camera that lists it for JPEG.
     *
     * <p>The back camera lists it and the front one does not. CameraX takes a colour space only
     * through a SessionConfig, and lets one go only as a whole: a session left bound makes CameraX
     * refuse the next bind. So each rebind here also proves the last session was let go.</p>
     */
    private static void exerciseColorSpace(CameraXModule module) throws Exception {
        assertFalse("starts on the back camera", module.isUsingFrontFacingCamera());
        if (Build.VERSION.SDK_INT < 34) {
            assertFalse("a session cannot be told about a colour space before API 34",
                    module.isColorSpaceSupported(CameraView.ColorSpace.DISPLAY_P3));
            module.setColorSpace(CameraView.ColorSpace.DISPLAY_P3);
            FakeCameraXHost.idle();
            assertEquals("so the request is declined",
                    CameraView.ColorSpace.SRGB, module.getColorSpace());
            assertTrue(module.isCameraBoundForTesting());
            return;
        }
        ColorSpace displayP3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3);
        assertTrue("the back camera lists Display P3 for JPEG",
                module.isColorSpaceSupported(CameraView.ColorSpace.DISPLAY_P3));
        assertSrgb("and its session is sRGB until asked", awaitSessionColorSpace(0));

        int sessions = sessionCount();
        module.setColorSpace(CameraView.ColorSpace.DISPLAY_P3);
        assertTrue("a colour space is the session's, so it rebinds",
                FakeCameraXHost.awaitBind(module));
        assertEquals(CameraView.ColorSpace.DISPLAY_P3, module.getColorSpace());
        assertEquals("the camera is asked for Display P3",
                displayP3, awaitSessionColorSpace(sessions));

        sessions = sessionCount();
        module.setQuality(module.getQuality() == CameraView.Quality.LOW
                ? CameraView.Quality.HIGH : CameraView.Quality.LOW);
        assertTrue("another setting still rebinds", FakeCameraXHost.awaitBind(module));
        assertEquals("and keeps the colour space", displayP3, awaitSessionColorSpace(sessions));

        sessions = sessionCount();
        module.setLensFacing(CameraView.LensFacing.FRONT);
        assertTrue("the front camera binds", FakeCameraXHost.awaitBind(module));
        assertFalse("though it lists no Display P3",
                module.isColorSpaceSupported(CameraView.ColorSpace.DISPLAY_P3));
        assertSrgb("so its session is sRGB", awaitSessionColorSpace(sessions));
        assertEquals("while the request stands for a camera that can",
                CameraView.ColorSpace.DISPLAY_P3, module.getColorSpace());

        sessions = sessionCount();
        module.setLensFacing(CameraView.LensFacing.BACK);
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertEquals("back on the back camera, it is Display P3 again",
                displayP3, awaitSessionColorSpace(sessions));

        sessions = sessionCount();
        module.setColorSpace(CameraView.ColorSpace.SRGB);
        assertTrue("putting it back rebinds", FakeCameraXHost.awaitBind(module));
        assertEquals(CameraView.ColorSpace.SRGB, module.getColorSpace());
        assertSrgb("and the session is sRGB", awaitSessionColorSpace(sessions));
    }

    /**
     * Whether a session is sRGB: named so, as CameraX names it to a camera that lists colour
     * spaces, or left unnamed, which is sRGB too.
     */
    private static void assertSrgb(String message, @Nullable ColorSpace colorSpace) {
        assertTrue(message + ", and was " + colorSpace, colorSpace == null
                || colorSpace.equals(ColorSpace.get(ColorSpace.Named.SRGB)));
    }

    /** How many sessions the camera has been asked to build so far. */
    private static int sessionCount() {
        return ShadowConfigurableCameraDevice.getCreatedConfigurations().size();
    }

    /**
     * The colour space of the first session built after the given count, or null for one that
     * names none. Sessions are built on CameraX's own threads, after the bind returns.
     */
    @Nullable
    private static ColorSpace awaitSessionColorSpace(int after) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            List<SessionConfiguration> created =
                    ShadowConfigurableCameraDevice.getCreatedConfigurations();
            if (created.size() > after) {
                return created.get(after).getColorSpace();
            }
            settle();
        }
        throw new AssertionError("the camera was never asked for a session");
    }

    /**
     * The profiles of a camera that writes JPEG in Display P3: three longs per entry, the colour
     * space's ordinal, the image format and the dynamic range profile.
     */
    @RequiresApi(34)
    private static ColorSpaceProfiles displayP3ForJpeg() {
        return new ColorSpaceProfiles(new long[] {
                ColorSpace.Named.DISPLAY_P3.ordinal(), ImageFormat.JPEG,
                ColorSpaceProfiles.UNSPECIFIED,
        });
    }

    /** Waits for the newest repeating request to hold, or free, both locks as wanted. */
    private static Boolean awaitLock(CameraXModule module, Boolean wanted) throws Exception {
        Boolean seen = null;
        for (int attempt = 0; attempt < 100; attempt++) {
            settle();
            List<CaptureRequest> requests =
                    ShadowCallbackCameraCaptureSession.getRepeatingRequests();
            if (requests.isEmpty()) {
                continue;
            }
            CaptureRequest last = requests.get(requests.size() - 1);
            seen = last.get(CaptureRequest.CONTROL_AE_LOCK);
            if (wanted.equals(seen) && wanted.equals(last.get(CaptureRequest.CONTROL_AWB_LOCK))) {
                return seen;
            }
        }
        return seen;
    }

    /**
     * A manual exposure longer than a preview frame: the camera's whole range is offered, the
     * preview is held to a fifteenth of a second with the ISO making up the light, and a picture
     * would take the whole exposure through options of its own.
     */
    private static void exerciseLongExposure(CameraXModule module) throws Exception {
        assertFalse("starts on the back camera", module.isUsingFrontFacingCamera());
        assertTrue(module.isManualExposureSupported());
        assertEquals("a picture may take the camera's longest", TimeUnit.SECONDS.toNanos(30),
                module.getMaxExposureTimeNanos());

        long fifth = TimeUnit.MILLISECONDS.toNanos(200);
        module.setIso(100);
        module.setExposureTimeNanos(fifth);
        Long previewTime = null;
        Integer previewIso = null;
        for (int attempt = 0; attempt < 100 && !Long.valueOf(66_666_667L).equals(previewTime);
                attempt++) {
            settle();
            List<CaptureRequest> requests =
                    ShadowCallbackCameraCaptureSession.getRepeatingRequests();
            if (!requests.isEmpty()) {
                CaptureRequest last = requests.get(requests.size() - 1);
                previewTime = last.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
                previewIso = last.get(CaptureRequest.SENSOR_SENSITIVITY);
            }
        }
        assertEquals("the preview is held to a fifteenth", Long.valueOf(66_666_667L), previewTime);
        assertEquals("and makes up the light with ISO", Integer.valueOf(300), previewIso);
        assertNotNull("a picture takes options of its own", module.longStillExposure());
        assertEquals(fifth, module.longStillExposure().exposureTimeNanos);
        assertEquals(100, module.longStillExposure().iso);

        module.setExposureTimeNanos(TimeUnit.MILLISECONDS.toNanos(10));
        assertNull("a picture within a preview frame takes the preview's",
                module.longStillExposure());
        module.setIso(0);
        module.setExposureTimeNanos(0);
        settle();
    }

    /**
     * A white balance and a manual exposure reach the camera together, since CameraX takes one
     * set of options for every request of a bind: neither drops the other. A long picture's own
     * options keep the white balance and the lock, and a white balance changed while one is
     * taken keeps the picture's exposure until it settles.
     */
    private static void exerciseWhiteBalanceWithManualExposure(CameraXModule module)
            throws Exception {
        module.setWhiteBalance(CameraView.WhiteBalance.TUNGSTEN);
        module.setExposureLocked(true);
        module.setIso(100);
        module.setExposureTimeNanos(TimeUnit.MILLISECONDS.toNanos(10));
        CaptureRequest preview = awaitRequest(request ->
                Integer.valueOf(100).equals(request.get(CaptureRequest.SENSOR_SENSITIVITY))
                        && Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT)
                                .equals(request.get(CaptureRequest.CONTROL_AWB_MODE)));
        assertEquals("the exposure", Long.valueOf(TimeUnit.MILLISECONDS.toNanos(10)),
                preview.get(CaptureRequest.SENSOR_EXPOSURE_TIME));
        assertEquals("beside the white balance", Integer.valueOf(
                        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
                preview.get(CaptureRequest.CONTROL_AWB_MODE));
        assertEquals("and the lock", Boolean.TRUE, preview.get(CaptureRequest.CONTROL_AE_LOCK));

        // A long picture's options, as takePicture swaps them in while it waits for its frame.
        long fifth = TimeUnit.MILLISECONDS.toNanos(200);
        module.setExposureTimeNanos(fifth);
        ReflectionHelpers.setField(module, "mLongExposureApplied", true);
        module.setWhiteBalance(CameraView.WhiteBalance.DAYLIGHT);
        CaptureRequest picture = awaitRequest(request ->
                Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
                        .equals(request.get(CaptureRequest.CONTROL_AWB_MODE)));
        assertEquals("a white balance changed mid-picture keeps the picture's exposure",
                Long.valueOf(fifth), picture.get(CaptureRequest.SENSOR_EXPOSURE_TIME));
        assertEquals(Boolean.TRUE, picture.get(CaptureRequest.CONTROL_AWB_LOCK));

        ReflectionHelpers.setField(module, "mLongExposureApplied", false);
        module.setExposureLocked(false);
        CaptureRequest settled = awaitRequest(request ->
                Boolean.FALSE.equals(request.get(CaptureRequest.CONTROL_AE_LOCK)));
        assertEquals("once settled, the preview is held to a fifteenth again",
                Long.valueOf(66_666_667L), settled.get(CaptureRequest.SENSOR_EXPOSURE_TIME));
        assertEquals("with the white balance", Integer.valueOf(
                        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
                settled.get(CaptureRequest.CONTROL_AWB_MODE));

        module.setWhiteBalance(CameraView.WhiteBalance.AUTO);
        module.setIso(0);
        module.setExposureTimeNanos(0);
        settle();
    }

    /** The latest repeating request once one matches, failing if none does in time. */
    private static CaptureRequest awaitRequest(Predicate<CaptureRequest> wanted)
            throws Exception {
        CaptureRequest last = null;
        for (int attempt = 0; attempt < 100; attempt++) {
            settle();
            List<CaptureRequest> requests =
                    ShadowCallbackCameraCaptureSession.getRepeatingRequests();
            if (requests.isEmpty()) {
                continue;
            }
            last = requests.get(requests.size() - 1);
            if (wanted.test(last)) {
                return last;
            }
        }
        throw new AssertionError("no repeating request matched; the last was " + last);
    }

    /** Lets CameraX's own threads catch up, since idling the main looper alone does not. */
    private static void settle() throws InterruptedException {
        FakeCameraXHost.idle();
        Thread.sleep(20);
        FakeCameraXHost.idle();
    }

    /**
     * A setting given the value it already has leaves the camera bound as it is, setter by
     * setter: a rebind stalls the preview, and an app restoring its settings in onResume sets
     * them all (#239). A change still rebinds.
     */
    private static void exerciseUnchangedSettings(CameraXModule module) {
        assertTrue(FakeCameraXHost.awaitBind(module));
        List<String> rebound = new ArrayList<>();
        reboundBy(module, "quality", () -> module.setQuality(module.getQuality()), rebound);
        reboundBy(module, "aspect ratio", () -> module.setMatchPreviewAspectRatio(
                module.isMatchPreviewAspectRatioEnabled()), rebound);
        reboundBy(module, "dynamic range",
                () -> module.setDynamicRange(module.getDynamicRange()), rebound);
        // No mode is no mode, whether it was last asked for as a photo mode or an extension.
        reboundBy(module, "photo mode", () -> module.setPhotoMode(module.getPhotoMode()),
                rebound);
        reboundBy(module, "extension", () -> module.setExtension(module.getExtension()),
                rebound);
        reboundBy(module, "photo mode after an extension",
                () -> module.setPhotoMode(module.getPhotoMode()), rebound);
        reboundBy(module, "stabilization",
                () -> module.setStabilizationEnabled(module.isStabilizationEnabled()), rebound);
        assertEquals("settings given their own value rebound the camera",
                Collections.emptyList(), rebound);

        long generation = module.bindGenerationForTesting();
        CameraView.Quality other = module.getQuality() == CameraView.Quality.LOW
                ? CameraView.Quality.HIGH : CameraView.Quality.LOW;
        module.setQuality(other);
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertTrue("a changed quality rebinds", module.bindGenerationForTesting() > generation);
        generation = module.bindGenerationForTesting();
        module.setMatchPreviewAspectRatio(!module.isMatchPreviewAspectRatioEnabled());
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertTrue("a changed aspect ratio rebinds",
                module.bindGenerationForTesting() > generation);
        module.setMatchPreviewAspectRatio(!module.isMatchPreviewAspectRatioEnabled());
        assertTrue(FakeCameraXHost.awaitBind(module));
    }

    /** Sets a setting and, if that bound the camera again, adds its name to the list. */
    private static void reboundBy(CameraXModule module, String setting, Runnable set,
            List<String> rebound) {
        long generation = module.bindGenerationForTesting();
        set.run();
        FakeCameraXHost.idle();
        assertTrue("unbound by the " + setting, FakeCameraXHost.awaitBind(module));
        if (module.bindGenerationForTesting() != generation) {
            rebound.add(setting);
        }
    }

    /** Anything that changes the bound configuration has to survive a rebind. */
    private static void exerciseRebinds(CameraXModule module) {
        for (CameraView.Quality quality : CameraView.Quality.values()) {
            module.setQuality(quality);
            assertTrue("expected a rebind for " + quality, FakeCameraXHost.awaitBind(module));
            assertEquals(quality, module.getQuality());
        }

        module.setMatchPreviewAspectRatio(false);
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertFalse(module.isMatchPreviewAspectRatioEnabled());

        module.setMatchPreviewAspectRatio(true);
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertTrue(module.isMatchPreviewAspectRatioEnabled());

        module.setMaxVideoDuration(5_000L);
        FakeCameraXHost.idle();
        assertEquals(5_000L, module.getMaxVideoDuration());

        module.setExtension(CameraView.Extension.NONE);
        FakeCameraXHost.idle();
        assertEquals(CameraView.Extension.NONE, module.getExtension());
    }
}
