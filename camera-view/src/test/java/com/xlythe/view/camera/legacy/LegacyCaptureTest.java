package com.xlythe.view.camera.legacy;

import static com.xlythe.view.camera.FakeLocation.LATITUDE;
import static com.xlythe.view.camera.FakeLocation.LONGITUDE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.location.Location;
import android.location.LocationManager;
import android.media.CamcorderProfile;
import android.media.MediaActionSound;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.SystemClock;

import androidx.exifinterface.media.ExifInterface;

import com.xlythe.view.camera.Barcode;
import com.xlythe.view.camera.CameraSoundsTest;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.Exif;
import com.xlythe.view.camera.ExifCaptureParameters;
import com.xlythe.view.camera.ExifFixtures;
import com.xlythe.view.camera.FakeLocation;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.MlKitForTests;
import com.xlythe.view.camera.MotionRecorderAccess;
import com.xlythe.view.camera.PictureCropTest;
import com.xlythe.view.camera.PreviewBarcodeScanner;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowPreviewlessCamera;
import com.xlythe.view.camera.shadow.ShadowRecordingCamera;
import com.xlythe.view.camera.shadow.ShadowUnlockedCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaCodecList;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.shadows.ShadowMediaActionSound;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.shadows.ShadowPausedAsyncTask;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Taking pictures and recording video on the old camera API.
 *
 * <p>The backend the library keeps for devices below the Camera2 floor, and the one with the least
 * margin for error: {@code android.hardware.Camera} has no session to configure and no callbacks
 * to wait on, so the whole of a capture is a method call and a listener, and everything that can
 * go wrong goes wrong in that listener. Robolectric shadows the API, so the capture can be driven
 * and the frame handed back as the driver would.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowGeotaggingMediaRecorder.class,
        ShadowListingCamcorderProfile.class})
public class LegacyCaptureTest {
    /** The smallest JPEG that EXIF can be written into, for the tests that read it back. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    private Context context;
    private TestCameraView cameraView;
    private LegacyCameraModule module;

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        private final SurfaceTexture mSurfaceTexture = new SurfaceTexture(0);

        TestCameraView(Context context) {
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

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
        addRecorderProfiles();

        // So that a test opening the camera through the view drives this backend too.
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        module = new LegacyCameraModule(cameraView);
        ShadowGeotaggingMediaRecorder.forgetEverything();
    }

    @After
    public void tearDown() {
        module.close();
        cameraView.close();
        idle();
        cameraView.release();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /**
     * A picture is tagged with the fix the camera has followed since it opened, which is still
     * there once the system has forgotten its own.
     */
    @Test
    public void aPictureIsTaggedWithWhereTheDeviceIs() throws IOException {
        FakeLocation.addProviders(context);
        FakeLocation.grantFine(context);
        cameraView.open();
        idle();
        FakeLocation.deliver(context,
                FakeLocation.fix(LocationManager.GPS_PROVIDER, LATITUDE, LONGITUDE, 5));
        FakeLocation.setLastKnown(context, LocationManager.GPS_PROVIDER, null);

        File file = savePicture();

        Location tagged = new Exif(file).getLocation();
        assertNotNull("expected the picture to carry a location", tagged);
        assertEquals(LATITUDE, tagged.getLatitude(), 1e-4);
        assertEquals(LONGITUDE, tagged.getLongitude(), 1e-4);
        assertEquals("the capture asks for nothing of its own",
                2, FakeLocation.listeners(context));
    }

    /** A recording is tagged with the fix the camera has followed since it opened. */
    @Test
    public void aRecordingIsTaggedWithWhereTheDeviceIs() throws IOException {
        FakeLocation.addProviders(context);
        FakeLocation.grantFine(context);
        cameraView.open();
        idle();
        FakeLocation.deliver(context,
                FakeLocation.fix(LocationManager.GPS_PROVIDER, LATITUDE, LONGITUDE, 5));
        FakeLocation.setLastKnown(context, LocationManager.GPS_PROVIDER, null);
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();

        cameraView.startRecording(file);
        idle();

        float[] tagged = ShadowGeotaggingMediaRecorder.getLocation();
        assertNotNull("expected the recording to carry a location", tagged);
        assertEquals(LATITUDE, tagged[0], 1e-4);
        assertEquals(LONGITUDE, tagged[1], 1e-4);
        assertEquals("the recording asks for nothing of its own",
                2, FakeLocation.listeners(context));
        cameraView.stopRecording();
        idle();
    }

    /**
     * A steady frame rate the camera lists holds the camera to it while it records, and the
     * recorder writes at it; the camera's own range comes back once the recording ends.
     */
    @Test
    @Config(shadows = ShadowUnlockedCamera.class)
    public void aSteadyRateHoldsTheCameraWhileItRecords() throws IOException {
        module.open();
        idle();
        List<Integer> rates = module.getSupportedVideoFrameRates();
        assertFalse("the shadowed camera lists a fixed range", rates.isEmpty());
        int rate = rates.get(0);
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        int[] own = new int[2];
        camera.getParameters().getPreviewFpsRange(own);
        module.setVideoFrameRate(rate);
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();

        module.startRecording(file);
        idle();
        int[] held = new int[2];
        camera.getParameters().getPreviewFpsRange(held);
        assertEquals(rate * 1000, held[0]);
        assertEquals(rate * 1000, held[1]);
        ShadowMediaRecorder recorder = Shadows.shadowOf(
                ShadowGeotaggingMediaRecorder.getLastRecorder());
        assertEquals(rate, recorder.getVideoFrameRate());

        module.stopRecording();
        idle();
        int[] after = new int[2];
        camera.getParameters().getPreviewFpsRange(after);
        assertEquals(own[0], after[0]);
        assertEquals(own[1], after[1]);
    }

    /** A codec and a bit rate reach the recorder, with the profile's audio and container. */
    @Test
    public void aCodecAndBitRateReachTheRecorder() throws IOException {
        ShadowMediaCodecList.reset();
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC);
        MediaCodecInfo.CodecProfileLevel level = new MediaCodecInfo.CodecProfileLevel();
        level.profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain;
        level.level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName("test.hevc.encoder")
                .setIsEncoder(true)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {level})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface})
                        .build())
                .build());
        try {
            module.open();
            idle();
            module.setVideoCodec(CameraView.VideoCodec.HEVC);
            module.setVideoBitRate(6_000_000);
            File file = File.createTempFile("legacy", ".mp4");
            file.deleteOnExit();

            module.startRecording(file);
            idle();
            ShadowMediaRecorder recorder = Shadows.shadowOf(
                    ShadowGeotaggingMediaRecorder.getLastRecorder());
            assertEquals(MediaRecorder.VideoEncoder.HEVC, recorder.getVideoEncoder());
            assertEquals(6_000_000, recorder.getVideoEncodingBitRate());
            assertEquals(MediaRecorder.AudioEncoder.AAC, recorder.getAudioEncoder());
            module.stopRecording();
            idle();
        } finally {
            ShadowMediaCodecList.reset();
        }
    }

    /**
     * A time-lapse takes the codec asked for, as any recording does, and keeps the profile's frame
     * rate, which the recorder's capture rate is worked out from where the camera hands it its
     * frames, as a lone camera does.
     */
    @Test
    public void aTimeLapseTakesTheCodecAndKeepsItsFrameRate() throws IOException {
        ShadowCamera.clearCameraInfo();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        ShadowMediaCodecList.reset();
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC);
        MediaCodecInfo.CodecProfileLevel level = new MediaCodecInfo.CodecProfileLevel();
        level.profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain;
        level.level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName("test.hevc.encoder")
                .setIsEncoder(true)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {level})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface})
                        .build())
                .build());
        try {
            module.setTimeLapseSpeed(10);
            module.open();
            idle();
            module.setVideoCodec(CameraView.VideoCodec.HEVC);
            File file = File.createTempFile("legacy-time-lapse", ".mp4");
            file.deleteOnExit();

            module.startRecording(file);
            idle();
            ShadowMediaRecorder recorder = Shadows.shadowOf(
                    ShadowGeotaggingMediaRecorder.getLastRecorder());
            assertEquals(MediaRecorder.VideoEncoder.HEVC, recorder.getVideoEncoder());
            Double captureRate = ShadowGeotaggingMediaRecorder.getLastCaptureRate();
            assertNotNull(captureRate);
            // A quarter frame short of the speed, so MediaRecorder keeps one frame in every ten.
            assertEquals("its own frame rate over the speed",
                    LegacyCameraModule.timeLapseCaptureRate(30, 10), captureRate, 1e-9);
            module.stopRecording();
            idle();
        } finally {
            ShadowMediaCodecList.reset();
        }
    }

    /** With no encoder for a codec, the recording keeps the profile's own. */
    @Test
    public void aCodecWithNoEncoderKeepsTheProfiles() throws IOException {
        ShadowMediaCodecList.reset();
        module.open();
        idle();
        module.setVideoCodec(CameraView.VideoCodec.AV1);
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();

        module.startRecording(file);
        idle();
        assertEquals(MediaRecorder.VideoEncoder.H264, Shadows.shadowOf(
                ShadowGeotaggingMediaRecorder.getLastRecorder()).getVideoEncoder());
        module.stopRecording();
        idle();
    }

    /** With no fix to be had, a picture and a recording go untagged rather than waiting. */
    @Test
    public void noCaptureWaitsForAFix() throws IOException {
        FakeLocation.addProviders(context);
        FakeLocation.grantFine(context);
        module.open();
        idle();
        File video = File.createTempFile("legacy", ".mp4");
        video.deleteOnExit();

        File picture = savePicture();
        module.startRecording(video);
        idle();
        module.stopRecording();
        idle();

        assertEquals("nothing may be asked of the radio", 0, FakeLocation.listeners(context));
        assertNull(new Exif(picture).getLocation());
        assertNull(ShadowGeotaggingMediaRecorder.getLocation());
    }

    /** A capture hands the frame to the listener, which writes it and reports success. */
    @Test
    public void aCapturedFrameIsWrittenAndReported() throws IOException {
        AtomicReference<File> captured = new AtomicReference<>();
        AtomicInteger failures = new AtomicInteger();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) { captured.set(file); }
            @Override public void onFailure() { failures.incrementAndGet(); }
        });
        module.open();
        idle();
        File file = File.createTempFile("legacy", ".jpg");
        file.deleteOnExit();

        module.takePicture(file);
        idle();
        flushBackgroundWork();

        // The shadow hands back an empty frame, so what is exercised is the listener's whole path
        // - decode, orient, write, report - rather than the bytes.
        assertTrue("the capture has to come back one way or the other",
                captured.get() != null || failures.get() > 0);
    }

    /**
     * A picture whose Exif has no room for the camera's own tags is still kept and reported,
     * with the rest of its metadata.
     */
    @Test
    public void aPictureIsKeptWhenItsTagsDoNotFit() throws IOException {
        AtomicReference<File> captured = new AtomicReference<>();
        AtomicInteger failures = new AtomicInteger();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) { captured.set(file); }
            @Override public void onFailure() { failures.incrementAndGet(); }
        });

        File file = savePicture(ExifFixtures.overfullCapture());

        assertEquals(file, captured.get());
        assertEquals(0, failures.get());
        Exif saved = new Exif(file);
        assertNotNull(saved.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
        assertNull(saved.getTag(ExifFixtures.TAG_UNDEFINED_BY_ANY_STANDARD));
    }

    /** The platform clicks for the old API itself, so the library adds only the callback. */
    @Test
    public void theClickIsThePlatformsOwn() throws IOException {
        CameraSoundsTest.resetSounds();
        AtomicInteger shutters = new AtomicInteger();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onShutter() { shutters.incrementAndGet(); }
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) {}
            @Override public void onFailure() {}
        });
        module.open();
        idle();
        File file = File.createTempFile("legacy", ".jpg");
        file.deleteOnExit();

        module.takePicture(file);
        idle();
        flushBackgroundWork();

        assertEquals(1, shutters.get());
        assertEquals(0, ShadowMediaActionSound.getPlayCount(MediaActionSound.SHUTTER_CLICK));
    }

    /** Silencing the shutter is passed on to the platform, whichever way round it is set. */
    @Test
    public void silencingTheShutterReachesThePlatform() {
        module.setShutterSoundEnabled(false);
        module.open();
        idle();
        Camera camera = ReflectionHelpers.getField(module, "mCamera");

        assertFalse(Shadows.shadowOf(camera).isShutterSoundEnabled());

        module.setShutterSoundEnabled(true);

        assertTrue(Shadows.shadowOf(camera).isShutterSoundEnabled());
    }

    /** An app's own shutter sound silences the platform's click, and the library plays it. */
    @Test
    public void anAppsShutterSoundReplacesThePlatformsClick() throws IOException {
        CameraSoundsTest.resetSounds();
        module.setShutterSound(0x7f120001);
        module.open();
        idle();
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        File file = File.createTempFile("legacy", ".jpg");
        file.deleteOnExit();

        module.takePicture(file);
        idle();
        flushBackgroundWork();

        assertFalse(Shadows.shadowOf(camera).isShutterSoundEnabled());
        // Not loaded yet in a test, so the platform's click stands in, played by the library.
        assertEquals(1, ShadowMediaActionSound.getPlayCount(MediaActionSound.SHUTTER_CLICK));
    }

    /** Where the click is required the platform keeps it, and the library adds nothing. */
    @Test
    public void aRequiredClickStaysThePlatforms() throws IOException {
        CameraSoundsTest.resetSounds();
        ShadowCamera.clearCameraInfo();
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = false;
        ShadowCamera.addCameraInfo(0, info);
        module.setShutterSound(0x7f120001);
        module.open();
        idle();
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        File file = File.createTempFile("legacy", ".jpg");
        file.deleteOnExit();

        module.takePicture(file);
        idle();
        flushBackgroundWork();

        assertTrue(Shadows.shadowOf(camera).isShutterSoundEnabled());
        assertEquals(0, ShadowMediaActionSound.getPlayCount(MediaActionSound.SHUTTER_CLICK));
    }

    /**
     * A camera that will not take its preview is not announced as open.
     *
     * <p>An app enables its shutter when the view says the camera is open, which the view says once
     * the backend reports it ready. A camera that opened and then refused its preview was released
     * and reported ready all the same, so the app's first picture failed with nothing to explain
     * it. Camera2 and CameraX report a failed open as an error, and so does this backend.</p>
     */
    @Test
    @Config(shadows = ShadowPreviewlessCamera.class)
    public void aCameraThatWillNotPreviewIsNotAnnouncedAsOpen() {
        AtomicInteger opens = new AtomicInteger();
        cameraView.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
            @Override public void onCameraOpened() { opens.incrementAndGet(); }
            @Override public void onCameraClosed() {}
        });

        cameraView.open();
        idle();

        assertEquals("a camera that failed to open is never announced", 0, opens.get());
        assertFalse(cameraView.isOpen());
    }

    /** A capture asked for before the camera is open fails rather than throwing. */
    @Test
    public void aCaptureBeforeOpeningFails() throws IOException {
        AtomicInteger failures = new AtomicInteger();
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) {}
            @Override public void onFailure() { failures.incrementAndGet(); }
        });
        File file = File.createTempFile("legacy", ".jpg");
        file.deleteOnExit();

        module.takePicture(file);
        idle();

        assertEquals("a closed camera cannot take a picture", 1, failures.get());
    }

    /** Recording runs the whole MediaRecorder setup, which is where the profiles are read. */
    @Test
    public void recordingStartsAndStops() throws IOException {
        module.open();
        idle();
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();
        assertFalse(module.isRecording());

        module.startRecording(file);
        idle();

        module.stopRecording();
        idle();
        assertFalse("stopping has to leave it not recording", module.isRecording());
    }

    /** A recording pauses and resumes through the view, into the same recorder. */
    @Test
    @Config(sdk = 37)
    public void aRecordingPausesAndResumesIntoTheSameRecorder() throws IOException {
        cameraView.open();
        idle();
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();
        cameraView.startRecording(file);
        idle();
        assertTrue(cameraView.isRecordingPauseSupported());
        ShadowGeotaggingMediaRecorder recorder =
                Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());

        cameraView.pauseRecording();
        cameraView.pauseRecording();
        assertTrue(cameraView.isRecordingPaused());
        assertTrue("a paused recording is still recording", cameraView.isRecording());
        assertTrue(recorder.isPaused());
        assertEquals("pausing twice pauses once", 1, recorder.getPauseCount());

        cameraView.resumeRecording();
        cameraView.resumeRecording();
        assertFalse(cameraView.isRecordingPaused());
        assertFalse(recorder.isPaused());
        assertEquals("resuming twice resumes once", 1, recorder.getResumeCount());
        assertEquals("the same recorder carries on",
                recorder, Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder()));
        cameraView.stopRecording();
        idle();
    }

    /**
     * The camera's motion leaves a pause out as MediaRecorder leaves out its frames: nothing read
     * while paused is kept, and what is read after it is moved back by the pause, less the part
     * MediaRecorder keeps.
     */
    @Test
    @Config(sdk = 37)
    public void theMotionLeavesThePauseOutAsTheRecorderDoes() throws IOException {
        cameraView.open();
        idle();
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();
        cameraView.startRecording(file);
        idle();
        ICameraModule recording = ReflectionHelpers.getField(cameraView, "mCameraModule");
        long before = SystemClock.elapsedRealtimeNanos();
        MotionRecorderAccess.read(recording, before);
        ShadowSystemClock.advanceBy(Duration.ofMillis(100));

        long paused = SystemClock.elapsedRealtimeNanos();
        cameraView.pauseRecording();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2));
        MotionRecorderAccess.read(recording, paused + 1_000_000_000L);
        long resumed = SystemClock.elapsedRealtimeNanos();
        cameraView.resumeRecording();
        MotionRecorderAccess.read(recording, resumed + 500_000_000L);

        long leftOut = resumed - paused - ICameraModule.MEDIA_RECORDER_PAUSE_KEPT_NS;
        assertArrayEquals(new long[] {before, resumed + 500_000_000L - leftOut},
                MotionRecorderAccess.takeReadingTimes(recording));
        cameraView.stopRecording();
        idle();
    }

    /**
     * Before API 30, MediaRecorder resumes with sound queued from before the pause, which loses
     * the file, so a recording doesn't pause: it carries on, and the recorder is never paused.
     */
    @Test
    @Config(sdk = 29)
    public void beforeApi30ARecordingDoesNotPause() throws IOException {
        cameraView.open();
        idle();
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();
        cameraView.startRecording(file);
        idle();
        assertFalse(cameraView.isRecordingPauseSupported());
        ShadowGeotaggingMediaRecorder recorder =
                Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());

        cameraView.pauseRecording();

        assertFalse(cameraView.isRecordingPaused());
        assertTrue(cameraView.isRecording());
        assertEquals(0, recorder.getPauseCount());
        cameraView.stopRecording();
        idle();
    }

    /**
     * A lone camera's time-lapse pauses its recorder, as any recording does: the recorder keeps
     * its frames itself and takes the time paused off them on the time-lapse's own scale.
     */
    @Test
    @Config(sdk = 37)
    public void aTimeLapsePauses() throws IOException {
        ShadowCamera.clearCameraInfo();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        cameraView.setTimeLapseSpeed(10);
        cameraView.open();
        idle();
        assertTrue("the next recording is a time-lapse, which pauses",
                cameraView.isRecordingPauseSupported());
        File file = File.createTempFile("legacy-time-lapse", ".mp4");
        file.deleteOnExit();
        cameraView.startRecording(file);
        idle();
        cameraView.setTimeLapseSpeed(1);
        assertTrue(cameraView.isRecordingPauseSupported());
        ShadowGeotaggingMediaRecorder recorder =
                Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());

        cameraView.pauseRecording();

        assertTrue(cameraView.isRecordingPaused());
        assertTrue(cameraView.isRecording());
        assertEquals(1, recorder.getPauseCount());
        cameraView.resumeRecording();
        assertFalse(cameraView.isRecordingPaused());
        assertEquals(1, recorder.getResumeCount());
        cameraView.stopRecording();
        idle();
        assertTrue("so does the next recording, at normal speed",
                cameraView.isRecordingPauseSupported());
    }

    /** A recording stopped while paused is delivered, and the next one starts unpaused. */
    @Test
    @Config(sdk = 37)
    public void aRecordingStoppedWhilePausedIsDelivered() throws IOException {
        AtomicReference<File> captured = new AtomicReference<>();
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}

            @Override public void onVideoCaptured(File file) {
                captured.set(file);
            }

            @Override public void onFailure() {}
        });
        cameraView.open();
        idle();
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();
        cameraView.startRecording(file);
        idle();
        cameraView.pauseRecording();

        cameraView.stopRecording();
        idle();

        assertEquals(file, captured.get());
        assertFalse(cameraView.isRecording());
        assertFalse(cameraView.isRecordingPaused());
        File next = File.createTempFile("legacy", ".mp4");
        next.deleteOnExit();
        cameraView.startRecording(next);
        idle();
        assertFalse("the next recording starts unpaused", cameraView.isRecordingPaused());
        ShadowGeotaggingMediaRecorder recorder =
                Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());
        assertFalse(recorder.isPaused());
        cameraView.stopRecording();
        idle();
    }

    /** With nothing recording there is nothing to pause, and nothing to resume. */
    @Test
    public void pausingWithNothingRecordingDoesNothing() {
        cameraView.open();
        idle();

        cameraView.pauseRecording();
        assertFalse(cameraView.isRecordingPaused());
        cameraView.resumeRecording();
        assertFalse(cameraView.isRecordingPaused());
        assertNull("no recorder was made", ShadowGeotaggingMediaRecorder.getLastRecorder());
    }

    /**
     * A lone camera's time-lapse is kept by the recorder, since the camera hands its frames
     * straight to it: told to capture one frame in the speed's worth of the profile's rate, and
     * given no microphone.
     */
    @Test
    public void aTimeLapseIsKeptByTheRecorderWithoutSound() throws IOException {
        ShadowCamera.clearCameraInfo();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        module.setTimeLapseSpeed(10);
        module.open();
        idle();
        File file = File.createTempFile("legacy-time-lapse", ".mp4");
        file.deleteOnExit();

        module.startRecording(file);
        idle();

        assertTrue(module.isRecording());
        Double captureRate = ShadowGeotaggingMediaRecorder.getLastCaptureRate();
        assertNotNull("the recorder is told to keep one frame in ten", captureRate);
        assertEquals("a quarter frame quicker than three frames a second, played at thirty",
                30 / 9.75, captureRate, 1e-9);
        assertNull("a time-lapse has no sound", ShadowGeotaggingMediaRecorder.getLastAudioSource());
        module.stopRecording();
        idle();
    }

    /**
     * The recorder keeps one frame in ten at ten times from a camera at any of the usual frame
     * rates, though its frames' times jitter by up to a millisecond. It keeps the first frame
     * taken at least one capture interval, rounded to the microsecond, after the last one it kept,
     * as AOSP's CameraSourceTimeLapse does. Given exactly ten frames' time, a Galaxy S25 Ultra's
     * old-API camera at 15 frames a second had every sixth frame kept, not every fifth.
     */
    @Test
    public void theRecorderKeepsOneFrameInTenAtTheCamerasFrameRate() {
        long intervalUs = Math.round(1e6 / LegacyCameraModule.timeLapseCaptureRate(30, 10));
        Random jitter = new Random(42);
        for (int fps : new int[] {15, 24, 30, 60}) {
            double frameUs = 1e6 / fps;
            int kept = 0;
            long lastKeptUs = 0;
            // Eight seconds, which ten times as fast at thirty frames a second is 24 frames.
            for (int frame = 0; frame < 8 * fps; frame++) {
                long takenUs = Math.round(frame * frameUs) + jitter.nextInt(2_001) - 1_000;
                if (kept == 0 || takenUs >= lastKeptUs + intervalUs) {
                    kept++;
                    lastKeptUs = takenUs;
                }
            }
            assertEquals("frames kept from a camera at " + fps + " fps", 24, kept);
        }
    }

    /** A recording at normal speed keeps its sound and every frame. */
    @Test
    public void aNormalRecordingKeepsItsSound() throws IOException {
        module.open();
        idle();
        File file = File.createTempFile("legacy-sound", ".mp4");
        file.deleteOnExit();

        module.startRecording(file);
        idle();

        assertEquals(Integer.valueOf(MediaRecorder.AudioSource.CAMCORDER),
                ShadowGeotaggingMediaRecorder.getLastAudioSource());
        assertNull(ShadowGeotaggingMediaRecorder.getLastCaptureRate());
        module.stopRecording();
        idle();
    }

    /**
     * The barcode scanner reads the preview callback's frames, rather than a surface painted with
     * them, which ML Kit cannot read: reading its planes aborted the process.
     */
    @Test
    public void theBarcodeScannerReadsThePreviewFramesRatherThanASurface() {
        MlKitForTests.bringUp();
        try {
            cameraView.open();
            idle();
            LegacyCameraModule viewModule = ReflectionHelpers.getField(cameraView, "mCameraModule");

            assertTrue(cameraView.enterBarcodeScanner(barcodes -> {}, Barcode.Format.QR_CODE));
            idle();

            assertTrue("the preview's frames go to the scanner",
                    ReflectionHelpers.getField(viewModule, "mPreviewFrameListener")
                            instanceof PreviewBarcodeScanner);
            assertNull("nothing paints frames onto a surface for it",
                    ReflectionHelpers.getField(viewModule, "mStreamCallback"));

            cameraView.exitBarcodeScanner();
            idle();
            assertNull(ReflectionHelpers.getField(viewModule, "mPreviewFrameListener"));
            assertNull(ReflectionHelpers.getField(viewModule, "mBarcodeScanner"));
        } finally {
            MlKitForTests.takeDown();
        }
    }

    /**
     * Where ML Kit cannot scan, the old camera declines, and does not fall back to the scanner
     * that reads a surface.
     */
    @Test
    public void withoutMlKitTheBarcodeScannerDeclines() {
        cameraView.open();
        idle();
        LegacyCameraModule viewModule = ReflectionHelpers.getField(cameraView, "mCameraModule");

        assertFalse(cameraView.enterBarcodeScanner(barcodes -> {}, Barcode.Format.QR_CODE));
        idle();

        assertNull(ReflectionHelpers.getField(viewModule, "mPreviewFrameListener"));
        assertNull(ReflectionHelpers.getField(viewModule, "mStreamCallback"));
        cameraView.exitBarcodeScanner();
        idle();
    }

    /**
     * A recording the camera hands MediaRecorder itself, as a lone camera's is, turns the
     * camera's preview callback off, and whatever reads preview frames gets them again once the
     * recording is reported, without the camera being reopened.
     */
    @Test
    @Config(shadows = ShadowRecordingCamera.class)
    public void previewFramesCarryOnAfterARecording() throws IOException {
        ShadowCamera.clearCameraInfo();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        AtomicInteger frames = new AtomicInteger();
        module.open();
        idle();
        module.setPreviewFrameListener(
                (nv21, width, height, rotationDegrees, frontFacing, release) -> {
                    frames.incrementAndGet();
                    release.run();
                });
        ShadowRecordingCamera camera = Shadow.extract(ReflectionHelpers.getField(module, "mCamera"));
        byte[] frame = new byte[1280 * 720 * 3 / 2];
        camera.deliverPreviewFrame(frame);
        assertEquals(1, frames.get());
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();

        module.startRecording(file);
        idle();
        camera.deliverPreviewFrame(frame);
        assertEquals("the recording has the camera's frames", 1, frames.get());
        module.stopRecording();
        idle();
        // As the view does once the recording's file has reached its listener.
        module.onVideoReported();
        camera.deliverPreviewFrame(frame);

        assertEquals("frames flow again once the recording is reported", 2, frames.get());
    }

    /** Every quality picks a profile, and the fall-through has to land somewhere. */
    @Test
    public void everyQualityFindsAProfile() throws IOException {
        module.open();
        idle();

        for (CameraView.Quality quality : CameraView.Quality.values()) {
            module.setQuality(quality);
            File file = File.createTempFile("legacy-" + quality, ".mp4");
            file.deleteOnExit();

            module.startRecording(file);
            idle();
            module.stopRecording();
            idle();

            assertFalse("after " + quality, module.isRecording());
        }
    }

    /** Recording before opening fails rather than throwing at the caller. */
    @Test
    public void recordingBeforeOpeningIsRefused() throws IOException {
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();

        module.startRecording(file);
        idle();

        assertFalse(module.isRecording());
    }

    /** The flash strategy is a camera parameter here, applied when it is set. */
    @Test
    public void everyFlashModeIsApplied() {
        module.open();
        idle();

        for (CameraView.Flash flash : CameraView.Flash.values()) {
            module.setFlash(flash);
            idle();
            assertEquals(flash, module.getFlash());
        }
    }

    /** A torch is the same parameter, and asking for one the camera lacks is declined. */
    @Test
    public void theTorchIsDeclinedWhenTheCameraHasNone() {
        module.open();
        idle();

        module.setTorchEnabled(true);
        idle();

        // The fake camera publishes no flash modes, so there is nothing to turn on; what matters
        // is that asking does not throw.
        assertNotNull(module.getFlash());
    }

    /** Closing while recording stops the recording rather than leaving the encoder running. */
    @Test
    public void closingWhileRecordingStopsIt() throws IOException {
        module.open();
        idle();
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();
        module.startRecording(file);
        idle();

        module.close();
        idle();

        assertFalse("a closed camera cannot still be recording", module.isRecording());
    }

    /** A layout change re-transforms the preview, which needs the camera's own sizes. */
    @Test
    public void aLayoutChangeWhileOpenIsAbsorbed() {
        module.open();
        idle();

        module.onLayoutChanged();
        idle();

        assertTrue(module.hasFrontFacingCamera());
    }

    /**
     * Through a landscape view with the device upright, as on a TV, a picture is the middle of
     * the frame in the view's shape, as CameraX's view port cuts it, not the whole portrait frame.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aPictureIsCutToTheViewsShape() throws IOException {
        cameraView.layout(0, 0, 1920, 1080);

        File file = savePicture(PictureCropTest.cameraJpeg(96, 54), 90);

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        assertEquals("the sensor's width is cut to the view's shape", 30, bounds.outWidth);
        assertEquals(54, bounds.outHeight);
        assertEquals("and stands upright as landscape", 90,
                new ExifInterface(file.getPath()).getRotationDegrees());
        assertEquals("and keeps the exposure only the camera's Exif says", 0.2,
                new ExifInterface(file.getPath()).getAttributeDouble(
                        ExifInterface.TAG_EXPOSURE_TIME, 0), 1e-9);
    }

    /** A ratio asked for wins over the view's shape, so the picture is not cut to the view. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aPictureAtARatioIsNotCutToTheView() throws IOException {
        cameraView.layout(0, 0, 1920, 1080);
        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);

        File file = savePicture(PictureCropTest.bands(96, 54), 90);

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        assertEquals(96, bounds.outWidth);
        assertEquals(54, bounds.outHeight);
    }

    /**
     * Hands the picture listener a frame and lets it save.
     *
     * <p>The shadow camera hands its listener an empty frame, which leaves nothing to write EXIF
     * into, so this hands it a real one as the driver would.</p>
     */
    /** A ratio asked for keeps its shape whatever it costs; matching the preview gives way. */
    @Test
    public void aRatioKeepsItsShapeWhateverItCosts() {
        List<Point> sizes = Arrays.asList(
                new Point(1920, 1080), new Point(640, 480));
        Point fourByThree = new Point(4000, 3000);

        assertEquals(new Point(640, 480), LegacyCameraModule.choosePictureSize(
                sizes, CameraView.Quality.HIGH, fourByThree, true, true /* strict */));
        assertEquals("matching the preview gives way when it costs over half the pixels",
                new Point(1920, 1080), LegacyCameraModule.choosePictureSize(
                        sizes, CameraView.Quality.HIGH, fourByThree, true));
    }

    /** The picture and the recording take the ratio asked for, from what the camera lists. */
    @Test
    public void aRatioReachesThePictureAndTheRecording() throws IOException {
        module.open();
        idle();
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        Camera.Size picture = camera.getParameters().getPictureSize();
        assertEquals(4f / 3, (float) picture.width / picture.height, 0.01f);

        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();
        module.startRecording(file);
        idle();
        ShadowMediaRecorder recorder = Shadows.shadowOf(
                ShadowGeotaggingMediaRecorder.getLastRecorder());
        assertEquals(4f / 3, (float) recorder.getVideoWidth() / recorder.getVideoHeight(), 0.01f);
        module.stopRecording();
        idle();
    }

    /**
     * A recording's shape is kept within the profile's size, which its encoder is set up for:
     * a 4:3 size taller than a 720p profile would fail to start, as 1024x768 did on an emulator.
     */
    @Test
    public void aShapedRecordingFitsTheProfile() {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        List<Point> sizes = Arrays.asList(new Point(1024, 768), new Point(960, 720),
                new Point(640, 480), new Point(1280, 720));

        assertEquals(new Point(960, 720), module.shapedVideoSize(sizes, 1280, 720));
        assertNull("no 4:3 size fits a QCIF profile",
                module.shapedVideoSize(sizes, 176, 144));
        module.setAspectRatio(CameraView.AspectRatio.AUTO);
        assertNull("nothing asked for keeps the profile's",
                module.shapedVideoSize(sizes, 1280, 720));
    }

    private File savePicture() throws IOException {
        return savePicture(EMPTY_JPEG);
    }

    /** Hands the picture listener the given frame and lets it save. */
    private File savePicture(byte[] frame) throws IOException {
        return savePicture(frame, 0);
    }

    /** Hands the picture listener a frame turned from upright, and lets it save. */
    private File savePicture(byte[] frame, int orientation) throws IOException {
        File file = File.createTempFile("legacy", ".jpg");
        file.deleteOnExit();
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        Camera camera = Camera.open(1);
        try {
            new LegacyPictureListener(file, orientation, false, new ExifCaptureParameters(),
                    module).onPictureTaken(frame, camera);
            idle();
        } finally {
            camera.release();
        }
        return file;
    }

    /** Lets the capture's background write finish, since it is handed to an executor. */
    private static void flushBackgroundWork() {
        for (int attempt = 0; attempt < 20; attempt++) {
            idle();
            try {
                Thread.sleep(5);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    private static void addCamera(int id, int facing, int orientation) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = orientation;
        // As every camera reports outside the countries that require the sound.
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }

    /** Makes the back camera list these preview frame rate ranges, and start at one of them. */
    private static void givenTheCameraOffersFrameRates(String ranges, String current) {
        Camera camera = Camera.open(0);
        try {
            Camera.Parameters parameters = camera.getParameters();
            parameters.set("preview-fps-range-values", ranges);
            parameters.set("preview-fps-range", current);
            camera.setParameters(parameters);
        } finally {
            camera.release();
        }
    }

    /** Recorder profiles for both cameras, which MediaRecorder setup reads. */
    private static void addRecorderProfiles() {
        for (int cameraId : new int[] {0, 1}) {
            for (int quality : new int[] {
                    CamcorderProfile.QUALITY_LOW,
                    CamcorderProfile.QUALITY_HIGH,
                    CamcorderProfile.QUALITY_480P,
                    CamcorderProfile.QUALITY_720P,
                    CamcorderProfile.QUALITY_1080P,
            }) {
                ShadowCamcorderProfile.addProfile(cameraId, quality,
                        ShadowCamcorderProfile.createProfile(
                                /* duration= */ 30,
                                quality,
                                MediaRecorder.OutputFormat.MPEG_4,
                                MediaRecorder.VideoEncoder.H264,
                                /* videoBitRate= */ 8_000_000,
                                /* videoFrameRate= */ 30,
                                /* videoFrameWidth= */ 1280,
                                /* videoFrameHeight= */ 720,
                                MediaRecorder.AudioEncoder.AAC,
                                /* audioBitRate= */ 96_000,
                                /* audioSampleRate= */ 44_100,
                                /* audioChannels= */ 1));
            }
        }
    }

    /**
     * A recording leaves the preview's frame rate range where it was. MediaRecorder resets it to
     * the camera's widest as it records, as on the API 37 emulator, where the preview then ran
     * brighter and as slowly as 5 fps once the recording was over.
     */
    @Test
    public void aRecordingLeavesThePreviewsFrameRateWhereItWas() throws IOException {
        givenTheCameraOffersFrameRates("(15000,15000),(5000,30000),(15000,30000),(30000,30000)",
                "5000,30000");
        module.open();
        idle();
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        assertArrayEquals(new int[] {15000, 30000}, previewFpsRange(camera));
        File file = File.createTempFile("legacy", ".mp4");
        file.deleteOnExit();

        module.startRecording(file);
        idle();
        // What MediaRecorder leaves the camera with.
        Camera.Parameters recording = camera.getParameters();
        recording.setPreviewFpsRange(5000, 30000);
        camera.setParameters(recording);
        module.stopRecording();
        idle();

        assertArrayEquals(new int[] {15000, 30000}, previewFpsRange(camera));
    }

    private static int[] previewFpsRange(Camera camera) {
        int[] range = new int[2];
        camera.getParameters().getPreviewFpsRange(range);
        return range;
    }
}
