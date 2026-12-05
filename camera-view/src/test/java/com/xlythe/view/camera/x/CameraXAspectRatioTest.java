package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;

import androidx.camera.core.AspectRatio;
import androidx.camera.video.Recorder;

import com.xlythe.view.camera.CameraView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The ratio asked for reaches CameraX's Recorder, which records in it; AUTO and VIEW leave the
 * Recorder its own, as before, the view's shape coming from the view port instead.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class CameraXAspectRatioTest {
    @Test
    public void eachRatioReachesTheRecorder() {
        assertEquals(AspectRatio.RATIO_4_3, recorded(CameraView.AspectRatio.RATIO_4_3));
        assertEquals("a square's recording stays 4:3",
                AspectRatio.RATIO_4_3, recorded(CameraView.AspectRatio.RATIO_1_1));
        assertEquals(AspectRatio.RATIO_16_9, recorded(CameraView.AspectRatio.RATIO_16_9));
    }

    @Test
    public void autoAndViewLeaveTheRecordersOwn() {
        int own = new Recorder.Builder().build().getAspectRatio();
        assertEquals(own, recorded(CameraView.AspectRatio.AUTO));
        assertEquals(own, recorded(CameraView.AspectRatio.VIEW));
    }

    private static int recorded(CameraView.AspectRatio aspectRatio) {
        return new Recorder.Builder()
                .setAspectRatio(CameraXModule.recorderAspectRatio(aspectRatio))
                .build()
                .getAspectRatio();
    }
}
