package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;

import androidx.camera.video.Recorder;

import com.xlythe.view.camera.CameraView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * A recording's codec and bit rate on CameraX: named to its Recorder, which encodes with them,
 * and left to CameraX where none was asked for.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class CameraXVideoFormatTest {
    @Test
    public void aCodecAndBitRateReachTheRecorder() {
        Recorder.Builder builder = new Recorder.Builder();
        CameraXModule.applyVideoFormat(builder, CameraView.VideoCodec.HEVC, 20_000_000);
        Recorder recorder = builder.build();

        assertEquals("video/hevc", recorder.getVideoMimeType());
        assertEquals(20_000_000, recorder.getTargetVideoEncodingBitRate());
    }

    @Test
    public void eachCodecIsNamedByItsType() {
        assertEquals("video/avc", mimeTypeFor(CameraView.VideoCodec.H264));
        assertEquals("video/av01", mimeTypeFor(CameraView.VideoCodec.AV1));
    }

    /** With nothing asked for, the Recorder is CameraX's own, as before. */
    @Test
    public void nothingAskedForLeavesCameraXsOwn() {
        Recorder own = new Recorder.Builder().build();
        Recorder.Builder builder = new Recorder.Builder();
        CameraXModule.applyVideoFormat(builder, CameraView.VideoCodec.AUTO, 0);
        Recorder recorder = builder.build();

        assertEquals(own.getVideoMimeType(), recorder.getVideoMimeType());
        assertEquals(own.getTargetVideoEncodingBitRate(),
                recorder.getTargetVideoEncodingBitRate());
    }

    private static String mimeTypeFor(CameraView.VideoCodec codec) {
        Recorder.Builder builder = new Recorder.Builder();
        CameraXModule.applyVideoFormat(builder, codec, 0);
        return builder.build().getVideoMimeType();
    }
}
