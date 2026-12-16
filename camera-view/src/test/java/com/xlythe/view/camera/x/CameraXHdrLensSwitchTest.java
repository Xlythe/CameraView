package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.DynamicRangeProfiles;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.DynamicRange;
import androidx.camera.core.Preview;
import androidx.camera.video.Quality;
import androidx.camera.video.Recorder;
import androidx.camera.video.VideoCapabilities;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * An HDR recording's lens switch on CameraX (#659). CameraX's Recorder carries a persistent
 * recording on to the other camera in the range its encoder was set up for, so an HDR recording
 * is carried where the other camera records the same range at the same size, and waits where it
 * records SDR, or where frames are drawn into it.
 *
 * <p>Robolectric's encoder list writes no HDR, so the cameras' recording capabilities are those
 * CameraX gives, with HLG added at the qualities it gives for SDR, as a phone with a Main 10
 * encoder lists them. Which camera streams HLG is the fake camera's own.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXHdrLensSwitchTest {
    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
    private CameraXModule module;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        CameraInfoAnswers.setAskerForTesting(CameraXHdrLensSwitchTest::askWithHlg);
    }

    @After
    public void tearDown() {
        if (host != null) {
            view.close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        CameraInfoAnswers.resetForTesting();
    }

    /** Both cameras record HLG at the same size, so an HDR recording can move between them. */
    @Test
    public void camerasThatBothRecordHdrCanSwitch() {
        open(FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        view.setDynamicRange(CameraView.DynamicRange.HDR);
        FakeCameraXHost.idle();
        assertTrue(FakeCameraXHost.awaitBind(module));

        assertEquals("the back camera records HLG", DynamicRange.HLG_10_BIT, rangeHere());
        assertTrue(view.isLensSwitchWhileRecordingSupported());
    }

    /**
     * The front camera streams no HLG, so CameraX would bind it in SDR, which the HDR encoder
     * can't take: the switch waits for the recording.
     */
    @Test
    public void aCameraWithoutHdrWaits() {
        open(FakeCamera2.BACK_ID);
        view.setDynamicRange(CameraView.DynamicRange.HDR);
        FakeCameraXHost.idle();
        assertTrue(FakeCameraXHost.awaitBind(module));

        assertEquals(DynamicRange.HLG_10_BIT, rangeHere());
        assertFalse(view.isLensSwitchWhileRecordingSupported());
    }

    /**
     * Only the same range moves, and an HDR one only undrawn: a drawn one is written through
     * CameraX's stream sharing, which loses the video at the switch.
     */
    @Test
    public void theRangeDecidesWhatMoves() {
        DynamicRange hlg = DynamicRange.HLG_10_BIT;
        assertTrue(CameraXModule.carriesRange(hlg, hlg, false));
        assertFalse("drawn HDR", CameraXModule.carriesRange(hlg, hlg, true));
        assertFalse("into SDR", CameraXModule.carriesRange(hlg, DynamicRange.SDR, false));
        assertFalse("into HDR", CameraXModule.carriesRange(DynamicRange.SDR, hlg, false));
        assertTrue(CameraXModule.carriesRange(DynamicRange.SDR, DynamicRange.SDR, false));
        assertTrue("drawn SDR", CameraXModule.carriesRange(DynamicRange.SDR, DynamicRange.SDR,
                true));
    }

    /** In SDR, the same cameras record alike, and can switch. */
    @Test
    public void inSdrTheyCanSwitch() {
        open(FakeCamera2.BACK_ID);

        assertEquals(DynamicRange.SDR, rangeHere());
        assertTrue(view.isLensSwitchWhileRecordingSupported());
    }

    /** Opens the view on the fake cameras, those named streaming HLG10. */
    private void open(@NonNull String... tenBit) {
        Application application = RuntimeEnvironment.getApplication();
        host = new FakeCameraXHost(() -> {
            for (String id : tenBit) {
                FakeCamera2.setCharacteristic(application, id,
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] {
                                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                                CameraMetadata
                                        .REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT});
                FakeCamera2.setCharacteristic(application, id,
                        CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES,
                        new DynamicRangeProfiles(new long[] {
                                DynamicRangeProfiles.HLG10,
                                DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10, 0}));
            }
        });
        view = host.getCameraView();
        module = ReflectionHelpers.getField(view, "mCameraModule");
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
    }

    /** The range the bound camera records in. */
    private DynamicRange rangeHere() {
        Object camera = ReflectionHelpers.getField(module, "mActiveCamera");
        CameraInfo info = ReflectionHelpers.callInstanceMethod(camera, "getCameraInfo");
        return ReflectionHelpers.callInstanceMethod(module, "recordingRange",
                ReflectionHelpers.ClassParameter.from(CameraInfo.class, info));
    }

    /** CameraX's answers, its recording capabilities with HLG beside SDR. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static Object askWithHlg(@NonNull CameraInfo info,
            @NonNull CameraInfoAnswers.Question question) {
        switch (question) {
            case CAMERA2:
                return Camera2CameraInfo.from(info);
            case ZOOM_STATE:
                return info.getZoomState();
            case PREVIEW_CAPABILITIES:
                return Preview.getPreviewCapabilities(info);
            case VIDEO_CAPABILITIES:
                return new WithHlg(Recorder.getVideoCapabilities(info));
            default:
                throw new IllegalArgumentException("Unknown question " + question);
        }
    }

    /** A camera's recording capabilities, with HLG at the qualities it records SDR at. */
    private static final class WithHlg implements VideoCapabilities {
        /** CameraX's own. */
        private final VideoCapabilities mSdr;

        WithHlg(@NonNull VideoCapabilities sdr) {
            mSdr = sdr;
        }

        @NonNull
        @Override
        public Set<DynamicRange> getSupportedDynamicRanges() {
            Set<DynamicRange> ranges = new HashSet<>(mSdr.getSupportedDynamicRanges());
            ranges.add(DynamicRange.HLG_10_BIT);
            return ranges;
        }

        @NonNull
        @Override
        public List<Quality> getSupportedQualities(@NonNull DynamicRange range) {
            return mSdr.getSupportedQualities(asSdr(range));
        }

        @Override
        public boolean isQualitySupported(@NonNull Quality quality, @NonNull DynamicRange range) {
            return mSdr.isQualitySupported(quality, asSdr(range));
        }

        @NonNull
        private static DynamicRange asSdr(@NonNull DynamicRange range) {
            return DynamicRange.HLG_10_BIT.equals(range) ? DynamicRange.SDR : range;
        }
    }
}
