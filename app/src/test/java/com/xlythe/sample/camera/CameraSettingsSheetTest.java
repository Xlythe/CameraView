package com.xlythe.sample.camera;

import static org.junit.Assert.assertEquals;

import com.xlythe.view.camera.CameraView;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** The settings sheet's frame rates: a short row, never #338's long list. */
public class CameraSettingsSheetTest {
    @Test
    public void theFrameRatesAreAutoAndTheCommonOnesTheCameraHas() {
        assertEquals(Collections.singletonList(CameraView.VIDEO_FRAME_RATE_AUTO),
                CameraSettingsSheet.offeredFrameRates(Collections.emptyList()));
        assertEquals(Arrays.asList(CameraView.VIDEO_FRAME_RATE_AUTO, 24, 30, 60),
                CameraSettingsSheet.offeredFrameRates(Arrays.asList(15, 24, 30, 60, 120)));
        assertEquals(Arrays.asList(CameraView.VIDEO_FRAME_RATE_AUTO, 30),
                CameraSettingsSheet.offeredFrameRates(Arrays.asList(15, 30)));
    }
}
