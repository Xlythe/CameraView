package com.xlythe.view.camera.x;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraCharacteristics;

/**
 * Which lenses CameraX can stream from. CameraX gives every stream a use case where the camera
 * lists them, and a lens without use cases of its own then refuses the session, as the API 37
 * emulator's front lenses did.
 */
@RunWith(RobolectricTestRunner.class)
public class CameraXLensTest {
    @Test
    @Config(sdk = 37)
    public void aLensWithoutUseCasesBehindACameraWithThemIsLeftOut() {
        CameraCharacteristics camera = characteristics(true, null);

        assertFalse(CameraXModule.streamsFromLens(camera, characteristics(false, null)));
        assertFalse("a lens that cannot preview", CameraXModule.streamsFromLens(camera,
                characteristics(false, new long[] {
                        CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_DEFAULT})));
        assertTrue(CameraXModule.streamsFromLens(camera, characteristics(false, new long[] {
                CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_DEFAULT,
                CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW})));
    }

    /** A camera that lists no use cases gets none from CameraX, so any lens streams. */
    @Test
    @Config(sdk = 37)
    public void aCameraWithoutUseCasesStreamsFromAnyLens() {
        assertTrue(CameraXModule.streamsFromLens(
                characteristics(false, null), characteristics(false, null)));
    }

    /** Stream use cases arrive in API 33. */
    @Test
    @Config(sdk = 31)
    public void beforeUseCasesAnyLensStreams() {
        assertTrue(CameraXModule.streamsFromLens(
                characteristics(false, null), characteristics(false, null)));
    }

    private static CameraCharacteristics characteristics(boolean listsUseCases,
            long[] useCases) {
        CameraCharacteristics characteristics =
                ShadowCameraCharacteristics.newCameraCharacteristics();
        ShadowCameraCharacteristics shadow = Shadow.extract(characteristics);
        shadow.set(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, listsUseCases
                ? new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE}
                : new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
        if (useCases != null) {
            shadow.set(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES, useCases);
        }
        return characteristics;
    }
}
