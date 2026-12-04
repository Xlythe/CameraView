package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Size;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * What an HDR recording drawn through an effect is made as: HEVC Main 10 told BT.2020 and HLG,
 * which is what makes the encoder convert and tag GL's frames as HLG, AAC audio timed on the
 * video's clock, and the limits MediaRecorder would have kept.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class HlgRecorderTest {
    private static HlgRecorder.Settings settings(long maxDurationMillis, long maxFileSize) {
        return new HlgRecorder.Settings(new Size(1920, 1080), 30, 20_000_000,
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51, 48_000, 2, 192_000, 90,
                null, maxDurationMillis, maxFileSize);
    }

    /** A log recording is told BT.2020 with SDR's transfer, so it plays flat, as log does. */
    @Test
    public void aLogRecordingIsNotToldHlg() {
        HlgRecorder.Settings log = settings(0, 0);
        log.log = true;
        MediaFormat format = HlgRecorder.videoFormat(log);

        assertEquals(MediaFormat.COLOR_STANDARD_BT2020,
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD));
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER));
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                format.getInteger(MediaFormat.KEY_PROFILE));
    }

    @Test
    public void theVideoIsHevcMain10ToldBt2020Hlg() {
        MediaFormat format = HlgRecorder.videoFormat(settings(0, 0));

        assertEquals(MediaFormat.MIMETYPE_VIDEO_HEVC, format.getString(MediaFormat.KEY_MIME));
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                format.getInteger(MediaFormat.KEY_PROFILE));
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51,
                format.getInteger(MediaFormat.KEY_LEVEL));
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020,
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD));
        assertEquals(MediaFormat.COLOR_TRANSFER_HLG,
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER));
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED,
                format.getInteger(MediaFormat.KEY_COLOR_RANGE));
        assertEquals(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                format.getInteger(MediaFormat.KEY_COLOR_FORMAT));
        assertEquals(1920, format.getInteger(MediaFormat.KEY_WIDTH));
        assertEquals(1080, format.getInteger(MediaFormat.KEY_HEIGHT));
        assertEquals(20_000_000, format.getInteger(MediaFormat.KEY_BIT_RATE));
        assertEquals(30, format.getInteger(MediaFormat.KEY_FRAME_RATE));
    }

    /** No level is set where none is known, so the encoder chooses. */
    @Test
    public void anUnknownLevelIsLeftToTheEncoder() {
        HlgRecorder.Settings unknown = new HlgRecorder.Settings(new Size(1280, 720), 30,
                8_000_000, 0, 48_000, 1, 96_000, 0, null, 0, 0);

        assertFalse(HlgRecorder.videoFormat(unknown).containsKey(MediaFormat.KEY_LEVEL));
    }

    @Test
    public void theAudioIsAacLc() {
        MediaFormat format = HlgRecorder.audioFormat(settings(0, 0));

        assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC, format.getString(MediaFormat.KEY_MIME));
        assertEquals(MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                format.getInteger(MediaFormat.KEY_AAC_PROFILE));
        assertEquals(48_000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE));
        assertEquals(2, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
        assertEquals(192_000, format.getInteger(MediaFormat.KEY_BIT_RATE));
    }

    /** A frame is captured as long after a known one as the frames between them take to play. */
    @Test
    public void audioIsTimedFromAFrameWhoseTimeIsKnown() {
        assertEquals(1_000_000_000L, HlgRecorder.audioTimeNanos(1_000_000_000L, 0, 0, 48_000));
        assertEquals(2_000_000_000L,
                HlgRecorder.audioTimeNanos(1_000_000_000L, 0, 48_000, 48_000));
        assertEquals("before the known frame", 500_000_000L,
                HlgRecorder.audioTimeNanos(1_000_000_000L, 24_000, 0, 48_000));
    }

    @Test
    public void theSizeLimitIsReachedAtTheLimit() {
        HlgRecorder.Settings limited = settings(0, 1_000_000);

        assertFalse(HlgRecorder.reachedLimit(limited, 999_999, 60_000_000));
        assertTrue(HlgRecorder.reachedLimit(limited, 1_000_000, 0));
    }

    /** The size limit is on the file, so the boxes indexing the samples count against it. */
    @Test
    public void theFileIsLargerThanItsSamples() {
        assertTrue(HlgRecorder.fileBytes(1_000, 1) > 1_000);
        assertTrue("each sample adds to the index",
                HlgRecorder.fileBytes(1_000, 100) > HlgRecorder.fileBytes(1_000, 1));
        assertTrue("samples a little under the limit reach it",
                HlgRecorder.reachedLimit(settings(0, 1_000_000),
                        HlgRecorder.fileBytes(999_000, 60), 0));
    }

    @Test
    public void theDurationLimitIsReachedAtTheLimit() {
        HlgRecorder.Settings limited = settings(2_000, 0);

        assertFalse(HlgRecorder.reachedLimit(limited, Long.MAX_VALUE - 1, 1_999_999));
        assertTrue(HlgRecorder.reachedLimit(limited, 0, 2_000_000));
    }

    /** No limit, as MediaRecorder takes 0, is never reached. */
    @Test
    public void noLimitIsNeverReached() {
        assertFalse(HlgRecorder.reachedLimit(settings(0, 0), Long.MAX_VALUE, Long.MAX_VALUE));
        assertFalse(HlgRecorder.reachedLimit(settings(-1, -1), Long.MAX_VALUE, Long.MAX_VALUE));
    }
}
