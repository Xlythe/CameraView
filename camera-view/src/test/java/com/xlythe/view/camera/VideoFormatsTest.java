package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodecList;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;

/**
 * What every backend shares in setting up a recording's video format: the steady frame rates a
 * camera lists, the codecs this device can encode, and a bit rate held to its encoder.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class VideoFormatsTest {
    @Before
    public void setUp() {
        ShadowMediaCodecList.reset();
    }

    @After
    public void tearDown() {
        ShadowMediaCodecList.reset();
    }

    /** Only the ranges that hold one rate count, each once, slowest first. */
    @Test
    public void onlyFixedRangesAreSteadyRates() {
        assertEquals(Arrays.asList(15, 24, 30, 60), VideoFormats.fixedFrameRates(Arrays.asList(
                new int[] {15, 30}, new int[] {30, 30}, new int[] {60, 60}, new int[] {24, 24},
                new int[] {15, 15}, new int[] {30, 30}, new int[] {7, 30})));
        assertEquals(Collections.emptyList(), VideoFormats.fixedFrameRates(Arrays.asList(
                new int[] {15, 30}, new int[] {0, 0})));
    }

    @Test
    public void eachCodecHasItsTypeAndEncoder() {
        assertNull(VideoFormats.mimeType(CameraView.VideoCodec.AUTO));
        assertEquals("video/avc", VideoFormats.mimeType(CameraView.VideoCodec.H264));
        assertEquals("video/hevc", VideoFormats.mimeType(CameraView.VideoCodec.HEVC));
        assertEquals("video/av01", VideoFormats.mimeType(CameraView.VideoCodec.AV1));

        assertEquals(MediaRecorder.VideoEncoder.DEFAULT,
                VideoFormats.mediaRecorderEncoder(CameraView.VideoCodec.AUTO));
        assertEquals(MediaRecorder.VideoEncoder.H264,
                VideoFormats.mediaRecorderEncoder(CameraView.VideoCodec.H264));
        assertEquals(MediaRecorder.VideoEncoder.HEVC,
                VideoFormats.mediaRecorderEncoder(CameraView.VideoCodec.HEVC));
        // MediaRecorder takes AV1 from Android 13.
        assertEquals(Build.VERSION.SDK_INT >= 33 ? MediaRecorder.VideoEncoder.AV1
                        : MediaRecorder.VideoEncoder.DEFAULT,
                VideoFormats.mediaRecorderEncoder(CameraView.VideoCodec.AV1));
    }

    /** A MIME type is read back as its codec, whatever its case, and one of no codec as none. */
    @Test
    public void eachTypeIsReadBackAsItsCodec() {
        for (CameraView.VideoCodec codec : new CameraView.VideoCodec[] {
                CameraView.VideoCodec.H264, CameraView.VideoCodec.HEVC,
                CameraView.VideoCodec.AV1}) {
            assertEquals(codec, VideoFormats.codecOf(VideoFormats.mimeType(codec)));
        }
        assertEquals(CameraView.VideoCodec.HEVC, VideoFormats.codecOf("VIDEO/HEVC"));
        assertNull(VideoFormats.codecOf("video/x-vnd.on2.vp9"));
        assertNull(VideoFormats.codecOf(null));
    }

    /** A codec is offered where this device has an encoder for it, and AUTO always. */
    @Test
    public void theCodecsOfferedAreTheEncodersThisDeviceHas() {
        assertEquals(EnumSet.of(CameraView.VideoCodec.AUTO), VideoFormats.recordableCodecs());

        // The platform lists its codecs once, so the list is read afresh with the encoders in it.
        ShadowMediaCodecList.reset();
        addEncoder("test.avc.encoder", MediaFormat.MIMETYPE_VIDEO_AVC, null);
        addEncoder("test.hevc.encoder", MediaFormat.MIMETYPE_VIDEO_HEVC, null);
        assertEquals(EnumSet.of(CameraView.VideoCodec.AUTO, CameraView.VideoCodec.H264,
                CameraView.VideoCodec.HEVC), VideoFormats.recordableCodecs());
    }

    @Test
    @Config(sdk = 37)
    public void av1IsOfferedWhereThereIsAnEncoder() {
        addEncoder("test.av1.encoder", MediaFormat.MIMETYPE_VIDEO_AV1, null);
        assertTrue(VideoFormats.recordableCodecs().contains(CameraView.VideoCodec.AV1));
    }

    /** A bit rate past what the encoder takes is held to its range; 0 stays the camera's own. */
    @Test
    public void aBitRateIsHeldToTheEncodersRange() {
        assertEquals("no encoder to ask: as it is", 80_000_000,
                VideoFormats.clampBitRate(CameraView.VideoCodec.HEVC, 80_000_000));

        ShadowMediaCodecList.reset();
        addEncoder("test.hevc.encoder", MediaFormat.MIMETYPE_VIDEO_HEVC, "1000-40000000");
        assertEquals(40_000_000,
                VideoFormats.clampBitRate(CameraView.VideoCodec.HEVC, 80_000_000));
        assertEquals(12_000_000,
                VideoFormats.clampBitRate(CameraView.VideoCodec.HEVC, 12_000_000));
        assertEquals(1000, VideoFormats.clampBitRate(CameraView.VideoCodec.HEVC, 10));
        assertEquals(0, VideoFormats.clampBitRate(CameraView.VideoCodec.HEVC, 0));
    }

    /** An encoder for a type, taking a range of bit rates where one is given. */
    static void addEncoder(String name, String mime, String bitRates) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, mime);
        if (bitRates != null) {
            format.setString("bitrate-range", bitRates);
        }
        MediaCodecInfo.CodecProfileLevel level = new MediaCodecInfo.CodecProfileLevel();
        if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)) {
            level.profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
            level.level = MediaCodecInfo.CodecProfileLevel.AVCLevel51;
        } else if (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)) {
            level.profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain;
            level.level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
        } else {
            level.profile = MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8;
            level.level = MediaCodecInfo.CodecProfileLevel.AV1Level51;
        }
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName(name)
                .setIsEncoder(true)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {level})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface})
                        .build())
                .build());
    }
}
