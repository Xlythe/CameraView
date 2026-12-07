package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.graphics.Rect;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowSlowPictureCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The buttons a camera answers: the camera key, Space, Enter, a headset's button, the volume keys
 * once they are turned on, a half-pressed shutter, and the stylus's button. Driven on the old
 * camera API, whose camera counts every picture asked of it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowSlowPictureCamera.class,
        ShadowListingCamcorderProfile.class})
public class CameraViewKeysTest {
    private Application context;
    private FocusRecordingCameraView cameraView;

    /**
     * Keeps every focus area asked for, and records what startRecording() records into a file
     * of the app's own, as a messaging app's view does for the conversation.
     */
    private static final class FocusRecordingCameraView extends CameraView {
        final List<Rect> focusAreas = new ArrayList<>();

        /** The files startRecording() recorded into. */
        final List<File> ownRecordings = new ArrayList<>();

        FocusRecordingCameraView(Context context) {
            super(context);
        }

        @Override
        public void startRecording() {
            File file = new File(getContext().getFilesDir(), "own-" + ownRecordings.size()
                    + ".mp4");
            ownRecordings.add(file);
            startRecording(file);
        }

        @Override
        public void focus(Rect focus, Rect metering) {
            focusAreas.add(focus);
            super.focus(focus, metering);
        }
    }

    @Before
    public void setUp() {
        ShadowSlowPictureCamera.reset();
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(0, info);
        addRecorderProfiles();

        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new FocusRecordingCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** Focused, the view hears the keys the window dispatches to it. */
    @Test
    public void aFocusedViewHearsItsKeys() {
        assertTrue(cameraView.isFocusable());
        cameraView.setFocusableInTouchMode(true);
        assertTrue(cameraView.requestFocus());
        long now = SystemClock.uptimeMillis();

        assertTrue(cameraView.dispatchKeyEvent(
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, 0)));
        assertTrue(cameraView.dispatchKeyEvent(
                new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, 0)));
        idle();

        assertEquals(1, ShadowSlowPictureCamera.getRequestCount());
    }

    /** Each shutter key pressed and let go takes one picture. */
    @Test
    public void eachShutterKeyTakesAPicture() {
        int[] keys = {KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE};
        for (int i = 0; i < keys.length; i++) {
            assertTrue(down(keys[i], 0));
            assertTrue(up(keys[i]));
            idle();
            assertEquals(KeyEvent.keyCodeToString(keys[i]) + " takes a picture",
                    i + 1, ShadowSlowPictureCamera.getRequestCount());
            // Lets the camera take the next one.
            ShadowSlowPictureCamera.deliverPicture(new byte[] {(byte) 0xFF, (byte) 0xD8});
            idle();
        }
    }

    /** The volume keys stay the system's until they are turned on, and then take pictures. */
    @Test
    public void theVolumeKeysAreOffUntilAskedFor() {
        assertFalse(cameraView.isVolumeKeysEnabled());
        assertFalse("the system keeps its volume", down(KeyEvent.KEYCODE_VOLUME_UP, 0));
        up(KeyEvent.KEYCODE_VOLUME_UP);
        idle();
        assertEquals(0, ShadowSlowPictureCamera.getRequestCount());

        cameraView.setVolumeKeysEnabled(true);
        assertTrue(down(KeyEvent.KEYCODE_VOLUME_DOWN, 0));
        assertTrue(up(KeyEvent.KEYCODE_VOLUME_DOWN));
        idle();

        assertEquals(1, ShadowSlowPictureCamera.getRequestCount());
    }

    /** A volume key held records for as long as it is held, and takes no picture. */
    @Test
    public void aHeldKeyRecordsUntilItIsLetGo() {
        cameraView.setVolumeKeysEnabled(true);
        assertEquals(CameraView.KeyHoldAction.RECORD, cameraView.getKeyHoldAction());

        down(KeyEvent.KEYCODE_VOLUME_UP, 0);
        holdPastTheTimeout();
        // A held key repeats its down, which does not start anything more.
        down(KeyEvent.KEYCODE_VOLUME_UP, 1);
        assertTrue("held, it records", cameraView.isRecording());

        up(KeyEvent.KEYCODE_VOLUME_UP);
        idle();

        assertFalse("let go, it stops", cameraView.isRecording());
        assertEquals("and took no picture", 0, ShadowSlowPictureCamera.getRequestCount());
    }

    /**
     * A held key records through startRecording(), as a pressed key takes its picture through
     * takePicture(), so a view that records into files of its own gets the key's video there.
     */
    @Test
    public void aHeldKeyRecordsThroughStartRecording() {
        down(KeyEvent.KEYCODE_CAMERA, 0);
        holdPastTheTimeout();

        assertEquals(1, cameraView.ownRecordings.size());
        assertTrue("and it records", cameraView.isRecording());

        up(KeyEvent.KEYCODE_CAMERA);
        idle();
        assertFalse(cameraView.isRecording());
    }

    /**
     * With a capture delay, a held key's recording counts down first, as every recording does,
     * and letting the key go before the count ends cancels it rather than leaving a recording to
     * start with nothing to stop it.
     */
    @Test
    public void aHeldKeyLetGoDuringTheCountCancelsIt() {
        cameraView.setCaptureDelay(3_000);

        down(KeyEvent.KEYCODE_CAMERA, 0);
        holdPastTheTimeout();
        assertTrue("it counts down", cameraView.isCountingDown());
        assertFalse(cameraView.isRecording());

        up(KeyEvent.KEYCODE_CAMERA);
        idle();
        assertFalse("let go, the count stops", cameraView.isCountingDown());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_000));

        assertFalse("and nothing records", cameraView.isRecording());
        assertEquals("nor is a picture taken", 0, ShadowSlowPictureCamera.getRequestCount());
    }

    /** Without the microphone, a held key takes the picture it would have taken briefly. */
    @Test
    public void aHeldKeyWithoutTheMicrophoneTakesAPicture() {
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO);

        down(KeyEvent.KEYCODE_CAMERA, 0);
        holdPastTheTimeout();
        assertFalse(cameraView.isRecording());
        up(KeyEvent.KEYCODE_CAMERA);
        idle();

        assertEquals(1, ShadowSlowPictureCamera.getRequestCount());
    }

    /** Set to burst, a held key takes pictures until it is let go. */
    @Test
    public void aHeldKeyCanBurstInstead() {
        cameraView.setKeyHoldAction(CameraView.KeyHoldAction.BURST);

        down(KeyEvent.KEYCODE_CAMERA, 0);
        holdPastTheTimeout();
        assertTrue("the burst asks the camera for its first picture",
                ShadowSlowPictureCamera.getRequestCount() >= 1);
        assertFalse(cameraView.isRecording());

        up(KeyEvent.KEYCODE_CAMERA);
        idle();
        int taken = ShadowSlowPictureCamera.getRequestCount();
        ShadowSlowPictureCamera.deliverPicture(new byte[] {(byte) 0xFF, (byte) 0xD8});
        idle();

        assertEquals("let go, the burst asks for no more", taken,
                ShadowSlowPictureCamera.getRequestCount());
    }

    /** A second key pressed while one is held is ignored, so it cannot cut a recording short. */
    @Test
    public void anotherKeyDuringAHoldIsIgnored() {
        down(KeyEvent.KEYCODE_SPACE, 0);
        holdPastTheTimeout();
        assertTrue(cameraView.isRecording());

        down(KeyEvent.KEYCODE_ENTER, 0);
        up(KeyEvent.KEYCODE_ENTER);
        idle();
        assertTrue("still recording", cameraView.isRecording());

        up(KeyEvent.KEYCODE_SPACE);
        idle();
        assertFalse(cameraView.isRecording());
    }

    /** A key the system cancelled takes no picture. */
    @Test
    public void aCancelledKeyTakesNoPicture() {
        long now = SystemClock.uptimeMillis();
        down(KeyEvent.KEYCODE_SPACE, 0);
        cameraView.onKeyUp(KeyEvent.KEYCODE_SPACE, new KeyEvent(now, now, KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_SPACE, 0, 0, 0, 0, KeyEvent.FLAG_CANCELED));
        idle();

        assertEquals(0, ShadowSlowPictureCamera.getRequestCount());
    }

    /** A half-pressed shutter focuses on the middle of the preview, and takes no picture. */
    @Test
    public void theFocusKeyFocusesOnTheMiddle() {
        assertTrue(down(KeyEvent.KEYCODE_FOCUS, 0));
        assertTrue(up(KeyEvent.KEYCODE_FOCUS));
        idle();

        assertEquals(1, cameraView.focusAreas.size());
        Rect area = cameraView.focusAreas.get(0);
        assertTrue("centred on the middle: " + area,
                area.contains(0, 0) && Math.abs(area.centerX()) <= 1
                        && Math.abs(area.centerY()) <= 1);
        assertEquals(0, ShadowSlowPictureCamera.getRequestCount());
    }

    /** While a picture waits for confirmation the keys are left for the app's own buttons. */
    @Test
    public void theKeysAreLeftAloneDuringAConfirmation() throws Exception {
        cameraView.setImageConfirmationEnabled(true);
        java.io.File file = java.io.File.createTempFile("confirm", ".jpg");
        file.deleteOnExit();
        cameraView.showImageConfirmation(file);
        assertTrue(cameraView.isImageConfirmationPending());

        assertFalse(down(KeyEvent.KEYCODE_SPACE, 0));
        assertEquals(0, ShadowSlowPictureCamera.getRequestCount());
    }

    /** The stylus's button pressed and let go while the pen hovers takes a picture. */
    @Test
    public void theStylusButtonTakesAPictureWhileHovering() {
        assertTrue(cameraView.dispatchGenericMotionEvent(
                stylus(MotionEvent.ACTION_HOVER_MOVE, MotionEvent.BUTTON_STYLUS_PRIMARY)));
        assertTrue(cameraView.dispatchGenericMotionEvent(
                stylus(MotionEvent.ACTION_HOVER_MOVE, 0)));
        idle();

        assertEquals(1, ShadowSlowPictureCamera.getRequestCount());
    }

    /** The same button pressed while the pen touches takes a picture rather than focusing. */
    @Test
    public void theStylusButtonTakesAPictureWhileTouching() {
        cameraView.dispatchTouchEvent(stylus(MotionEvent.ACTION_DOWN, 0));
        cameraView.dispatchTouchEvent(
                stylus(MotionEvent.ACTION_MOVE, MotionEvent.BUTTON_STYLUS_PRIMARY));
        cameraView.dispatchTouchEvent(stylus(MotionEvent.ACTION_MOVE, 0));
        idle();

        assertEquals(1, ShadowSlowPictureCamera.getRequestCount());
    }

    /** The stylus's button held records, as a held key does. */
    @Test
    public void theStylusButtonHeldRecords() {
        cameraView.dispatchGenericMotionEvent(
                stylus(MotionEvent.ACTION_HOVER_MOVE, MotionEvent.BUTTON_STYLUS_PRIMARY));
        holdPastTheTimeout();
        assertTrue(cameraView.isRecording());

        cameraView.dispatchGenericMotionEvent(stylus(MotionEvent.ACTION_HOVER_MOVE, 0));
        idle();

        assertFalse(cameraView.isRecording());
    }

    /**
     * A key going down, as the view hears it with focus, or as an activity passes it on. A view
     * group only dispatches to itself while focused, which the platform arranges.
     */
    private boolean down(int keyCode, int repeat) {
        long now = SystemClock.uptimeMillis();
        return cameraView.onKeyDown(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, repeat));
    }

    private boolean up(int keyCode) {
        long now = SystemClock.uptimeMillis();
        return cameraView.onKeyUp(keyCode, new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    /** A stylus event in the middle of the view, with the given buttons down. */
    private static MotionEvent stylus(int action, int buttonState) {
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_STYLUS;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = 540;
        coords.y = 960;
        long now = SystemClock.uptimeMillis();
        return MotionEvent.obtain(now, now, action, 1,
                new MotionEvent.PointerProperties[] {properties},
                new MotionEvent.PointerCoords[] {coords}, 0 /* metaState */, buttonState,
                1f, 1f, 0 /* deviceId */, 0 /* edgeFlags */, InputDevice.SOURCE_STYLUS,
                0 /* flags */);
    }

    private static void holdPastTheTimeout() {
        shadowOf(Looper.getMainLooper())
                .idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 50));
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /** Recorder profiles for the camera, which MediaRecorder setup reads. */
    private static void addRecorderProfiles() {
        for (int quality : new int[] {
                CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_HIGH,
                CamcorderProfile.QUALITY_480P,
                CamcorderProfile.QUALITY_720P,
                CamcorderProfile.QUALITY_1080P,
        }) {
            ShadowCamcorderProfile.addProfile(0, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                            8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000,
                            44_100, 1));
        }
    }
}
