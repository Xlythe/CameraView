package com.xlythe.view.camera.x;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;
import androidx.camera.camera2.impl.DisplayInfoManager;
import androidx.camera.core.CameraXConfig;
import androidx.camera.core.ExperimentalRetryPolicy;
import androidx.camera.core.RetryPolicy;
import androidx.camera.core.impl.ExtendedCameraConfigProviderStore;
import androidx.camera.extensions.ExtensionsManager;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.internal.utils.CodecUtil;

import com.google.common.util.concurrent.ListenableFuture;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.robolectric.Robolectric;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Stands CameraX up against Robolectric's camera2 shadows.
 *
 * <p>From 1.7 camera-camera2 is built on camera2-pipe, which still reaches the platform through
 * the CameraManager, CameraDevice and CameraCaptureSession the Camera2 tests already drive, so the
 * module can be exercised without a device. Four things have to be arranged that a real app gets
 * for free:</p>
 *
 * <ul>
 *   <li>the backend has to be named, because CameraX discovers it through manifest metadata a
 *       unit test does not merge;</li>
 *   <li>the camera has to report characteristics, which the shadows leave empty;</li>
 *   <li>the view has to be attached to a window, because the module will not bind to a host that
 *       is not showing;</li>
 *   <li>and an availability callback has to actually be called, which
 *       {@code ShadowAnnouncingCameraManager} arranges. Pipe discovers cameras by waiting to be
 *       told, so without it discovery never completes.</li>
 * </ul>
 */
public final class FakeCameraXHost {
    /** How long {@link #await} waits for its condition before giving up. */
    private static final long AWAIT_TIMEOUT_MILLIS = 10_000;
    /** How long {@link #await} yields to CameraX's threads between looks. */
    private static final long AWAIT_POLL_MILLIS = 20;

    private static boolean sConfigured;

    /** ExtensionsManager's process-wide fields, which {@link #forgetExtensions} clears. */
    private static final String[] EXTENSIONS_STATE =
            {"sInitializeFuture", "sDeinitializeFuture", "sExtensionsManager"};

    /** How many CameraX starts have failed an attempt in this process, for a test to wait on. */
    private static final AtomicInteger sFailedAttempts = new AtomicInteger();

    private final ActivityController<Activity> mController;
    private final HostedCameraView mCameraView;

    /** A CameraView whose SurfaceTexture is always available. */
    public static class HostedCameraView extends CameraView {
        private final SurfaceTexture mSurfaceTexture = new SurfaceTexture(0);

        HostedCameraView(Context context) {
            super(context);
        }

        @Override
        public SurfaceTexture getSurfaceTexture() {
            return mSurfaceTexture;
        }

        void release() {
            mSurfaceTexture.release();
        }
    }

    public FakeCameraXHost() {
        this(() -> {});
    }

    /**
     * @param beforeCameraX changes the fake device once it is set up, before the view starts
     *     CameraX, which looks at the device as it starts
     */
    public FakeCameraXHost(@NonNull Runnable beforeCameraX) {
        Context application = org.robolectric.RuntimeEnvironment.getApplication();
        ShadowPackageManager packageManager = Shadows.shadowOf(application.getPackageManager());
        packageManager.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true);
        packageManager.setSystemFeature(PackageManager.FEATURE_CAMERA, true);
        packageManager.setSystemFeature(PackageManager.FEATURE_CAMERA_FRONT, true);
        FakeCamera2.addBackAndFrontCameras(application);
        addVideoEncoder();
        configureOnce();
        beforeCameraX.run();

        mController = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = mController.get();
        mCameraView = new HostedCameraView(activity);
        activity.setContentView(mCameraView, new ViewGroup.LayoutParams(1080, 1920));
        mCameraView.layout(0, 0, 1080, 1920);
        idle();
    }

    /**
     * Gives the fake device an H.264 encoder.
     *
     * <p>Robolectric starts with no codecs at all, and CameraX resolves encoder capabilities while
     * working out what it can record: with an empty codec list
     * {@code MediaCodecList.getInfoFor} throws out of bounds from inside
     * DefaultEncoderProfilesProvider. Every real device has an AVC encoder, so the fake has one
     * too.</p>
     *
     * <p>It has to be described through a MediaFormat rather than
     * {@code CodecCapabilities.createFromProfileLevel}, which reports no video capabilities at
     * all: CameraX asks the encoder which widths, heights and frame rates it supports before it
     * will agree to record, and a codec that cannot answer that is worse than no codec.</p>
     */
    private static void addVideoEncoder() {
        forgetEncoders();
        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 17_000_000);
        MediaCodecInfo.CodecProfileLevel profileLevel = new MediaCodecInfo.CodecProfileLevel();
        profileLevel.profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
        profileLevel.level = MediaCodecInfo.CodecProfileLevel.AVCLevel51;
        MediaCodecInfo.CodecCapabilities capabilities =
                org.robolectric.shadows.MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(
                                new MediaCodecInfo.CodecProfileLevel[] {profileLevel})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                        })
                        .build();
        org.robolectric.shadows.ShadowMediaCodecList.addCodec(
                org.robolectric.shadows.MediaCodecInfoBuilder.newBuilder()
                        .setName("fake.avc.encoder")
                        .setIsEncoder(true)
                        .setIsHardwareAccelerated(true)
                        .setCapabilities(capabilities)
                        .build());
    }

    /**
     * Gives the fake device an AAC encoder beside its H.264 one, which CameraX then lists, so a
     * recorder that asks for AAC sound is bound rather than refused.
     */
    public static void addAacEncoder() {
        MediaFormat format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
        MediaCodecInfo.CodecProfileLevel profileLevel = new MediaCodecInfo.CodecProfileLevel();
        profileLevel.profile = MediaCodecInfo.CodecProfileLevel.AACObjectLC;
        org.robolectric.shadows.ShadowMediaCodecList.addCodec(
                org.robolectric.shadows.MediaCodecInfoBuilder.newBuilder()
                        .setName("fake.aac.encoder")
                        .setIsEncoder(true)
                        .setCapabilities(org.robolectric.shadows.MediaCodecInfoBuilder
                                .CodecCapabilitiesBuilder.newBuilder()
                                .setMediaFormat(format)
                                .setIsEncoder(true)
                                .setProfileLevels(
                                        new MediaCodecInfo.CodecProfileLevel[] {profileLevel})
                                .build())
                        .build());
        CodecUtil.INSTANCE.reset();
    }

    /**
     * Empties the fake device's codec list, and CameraX's reading of it. CameraX keeps the list
     * it first reads for the whole process, which Robolectric keeps across tests, so a list left
     * by an earlier test would otherwise outlast it.
     */
    public static void forgetEncoders() {
        org.robolectric.shadows.ShadowMediaCodecList.reset();
        CodecUtil.INSTANCE.reset();
    }

    /**
     * Names CameraX's backend, once per process. Configuration is process-wide and refuses to be
     * repeated, while Robolectric reuses the process across the methods of a test class.
     */
    private static void configureOnce() {
        if (sConfigured) {
            return;
        }
        sConfigured = true;
        ProcessCameraProvider.configureInstance(configWithWallClockRetry());
    }

    /** CameraX's default configuration, retrying a start that failed on the wall clock. */
    @androidx.annotation.OptIn(markerClass = ExperimentalRetryPolicy.class)
    private static CameraXConfig configWithWallClockRetry() {
        return CameraXConfig.Builder.fromConfig(
                        androidx.camera.camera2.Camera2Config.defaultConfig())
                .setCameraProviderInitRetryPolicy(new WallClockRetryPolicy())
                .build();
    }

    /**
     * Retries a CameraX start that failed after a wait on the wall clock.
     *
     * <p>CameraX waits between attempts by posting the next one to its scheduler's looper, whose
     * clock Robolectric holds still. A start that failed once never tried again, and the test
     * waited out its deadline for a camera that wasn't coming. This policy waits on the thread
     * the attempt failed on, which has nothing else to do while CameraX starts. It then has the
     * next attempt posted with no delay. It gives up after {@link #GIVE_UP_MILLIS}, and at once
     * on a configuration that can't work, as CameraX's own policy does.</p>
     */
    @ExperimentalRetryPolicy
    private static final class WallClockRetryPolicy implements RetryPolicy {
        /** How long a failed attempt waits before the next one. */
        private static final long RETRY_DELAY_MILLIS = 100;
        /** How long after the first failure the attempts go on before the start fails. */
        private static final long GIVE_UP_MILLIS = 5_000;

        /**
         * When the current start's first attempt failed, in wall-clock milliseconds, or 0
         * before then. Only read and written on CameraX's camera executor.
         */
        private long mFirstFailureMillis;

        @NonNull
        @Override
        @WorkerThread
        public RetryConfig onRetryDecisionRequested(@NonNull ExecutionState executionState) {
            sFailedAttempts.incrementAndGet();
            if (executionState.getStatus() == ExecutionState.STATUS_CONFIGURATION_FAIL) {
                return RetryConfig.NOT_RETRY;
            }
            long now = System.currentTimeMillis();
            if (executionState.getNumOfAttempts() <= 1) {
                mFirstFailureMillis = now;
            }
            if (now - mFirstFailureMillis >= GIVE_UP_MILLIS) {
                return RetryConfig.NOT_RETRY;
            }
            try {
                Thread.sleep(RETRY_DELAY_MILLIS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return RetryConfig.NOT_RETRY;
            }
            return new RetryConfig.Builder().setRetryDelayInMillis(0).build();
        }
    }

    /**
     * Shuts CameraX's process-wide provider down and forgets the display camera-camera2 found
     * for it, so the next host configures it afresh against the cameras the shadow lists then and
     * the display of the test running then.
     *
     * <p>Robolectric resets the shadowed camera service between test methods, and between test
     * classes, but keeps the process, and with it a provider that still describes the cameras of
     * an earlier test: it cannot bind them. A test that made a host calls this once it is
     * released, and a test that binds calls it first as well, whatever ran before it.</p>
     */
    public static void shutDownCameraX() {
        if (sConfigured) {
            // A start still under way, the module's own among them, finishes first: one that
            // lands after the shutdown would hand the next test's provider this one's cameras.
            try {
                awaitDone(ProcessCameraProvider.getInstance(
                        org.robolectric.RuntimeEnvironment.getApplication()));
            } catch (AssertionError | RuntimeException e) {
                // A start that failed leaves nothing running.
            }
        }
        // Shut down whether or not CameraX started: a failed start keeps its configuration, and
        // only a shutdown takes it away. Asking for the provider where CameraX isn't configured
        // would start it with no configuration at all.
        awaitDone(ProcessCameraProvider.shutdown());
        // camera-camera2 looks the display up once per process, through the application that
        // first started CameraX, and sizes a preview from it the first time one is needed. A
        // start with no cameras sizes nothing, and once Robolectric replaces that application its
        // display service lists no displays: the next start with cameras fails, and its retry
        // waits on a clock Robolectric holds still. Dropping the lookup makes the next start find
        // the current test's display.
        DisplayInfoManager.Companion.releaseInstance();
        forgetExtensions();
        sConfigured = false;
    }

    /**
     * Drops ExtensionsManager's process-wide state, so the next test makes one for its own
     * cameras.
     *
     * <p>ExtensionsManager keeps the manager it made, and whether its cameras had photo modes,
     * for the rest of the process. A start that failed is kept too, and is what every later ask
     * returns. Its own shutdown neither drops a failed start nor, below API 33, the manager, so
     * the fields are cleared here. A module asks for it on its characteristics thread, which is
     * waited out first: an ask from a test that has ended runs against cameras Robolectric has
     * taken away, fails, and would otherwise be what the next test is handed.</p>
     */
    private static void forgetExtensions() {
        Executor executor =
                ReflectionHelpers.getStaticField(CameraXModule.class, "CHARACTERISTICS_EXECUTOR");
        // Twice: the ask queues what it does with the answer behind whatever comes after it.
        awaitQueued(executor);
        awaitQueued(executor);
        for (String field : EXTENSIONS_STATE) {
            ReflectionHelpers.setStaticField(ExtensionsManager.class, field, null);
        }
        ExtendedCameraConfigProviderStore.clear();
    }

    /** Waits for what the modules have handed their characteristics thread so far. */
    public static void awaitCharacteristics() {
        awaitQueued(
                ReflectionHelpers.getStaticField(CameraXModule.class, "CHARACTERISTICS_EXECUTOR"));
    }

    /** Waits for what an executor that runs one task at a time has been handed so far. */
    private static void awaitQueued(@NonNull Executor executor) {
        CountDownLatch done = new CountDownLatch(1);
        executor.execute(done::countDown);
        try {
            if (!done.await(AWAIT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("The executor never caught up");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Idles until the future is done, and returns its value. CameraX finishes some of its work
     * on the main looper, which only runs here when it is idled.
     */
    private static <T> T awaitDone(ListenableFuture<T> future) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!future.isDone()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("CameraX did not finish in time");
            }
            idle();
            try {
                Thread.sleep(20);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        }
        try {
            return future.get();
        } catch (ExecutionException error) {
            throw new AssertionError(error.getCause());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    /** How many attempts to start CameraX have failed in this process. */
    public static int failedStartAttempts() {
        return sFailedAttempts.get();
    }

    public HostedCameraView getCameraView() {
        return mCameraView;
    }

    /** Runs everything posted to the main looper, which is where the module keeps its state. */
    public static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /**
     * Idles until the module reports a bound camera, or gives up.
     *
     * <p>Pipe does its discovery on its own coroutine dispatchers, which are backed by real
     * threads here, so this yields between passes rather than spinning: idling the main looper
     * alone would never let that work progress.</p>
     *
     * @return whether a camera was bound
     */
    public static boolean awaitBind(CameraXModule module) {
        return await(module::isCameraBoundForTesting);
    }

    /**
     * Idles until the condition holds, or gives up, as {@link #awaitBind} does.
     *
     * <p>It returns as soon as the condition holds, so the deadline costs a passing test nothing.
     * The deadline is long because those threads compete with everything else on the machine: a
     * bind took over two seconds under a loaded build.</p>
     *
     * @return whether the condition held in time
     */
    public static boolean await(BooleanSupplier condition) {
        // The wall clock, because Robolectric's SystemClock stands still while the looper waits.
        long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MILLIS;
        while (true) {
            idle();
            if (condition.getAsBoolean()) {
                return true;
            }
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(AWAIT_POLL_MILLIS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** Takes the host out of sight, as leaving for another app does, without closing the camera. */
    public void leave() {
        mController.pause().stop();
        idle();
    }

    /** Brings the host back after {@link #leave}. */
    public void comeBack() {
        mController.restart().start().resume();
        idle();
    }

    public void release() {
        mCameraView.release();
        mController.pause().stop().destroy();
        idle();
    }
}
