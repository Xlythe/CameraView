package com.xlythe.view.camera.edit;

import android.graphics.RectF;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.util.Collections;
import com.xlythe.view.camera.AudioProcessor;
import com.xlythe.view.camera.CameraView;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class VideoEditsTest {

    @Test
    public void anEmptyRequestChangesNothing() {
        VideoEdits edits = new VideoEdits.Builder().build();

        assertEquals(0, edits.getStartMs());
        assertEquals(VideoEdits.UNSET_TIME_MS, edits.getEndMs());
        assertNull(edits.getCrop());
        assertEquals(1f, edits.getScaleX(), 0f);
        assertEquals(1f, edits.getScaleY(), 0f);
        assertEquals(VideoEdits.UNSET_HEIGHT, edits.getOutputHeight());
        assertEquals(0, edits.getRotationDegrees());
        assertFalse(edits.isAudioRemoved());
        assertNull(edits.getAudioSource());
        assertFalse(edits.isStabilized());
    }

    @Test
    public void steadyingIsKept() {
        assertTrue(new VideoEdits.Builder().setStabilized(true).build().isStabilized());
        assertFalse(new VideoEdits.Builder().setStabilized(true).setStabilized(false).build()
                .isStabilized());
    }

    @Test
    public void everyEditIsKept() {
        File audio = new File("music.m4a");

        VideoEdits edits = new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 4_000)
                .setCrop(new RectF(0.1f, 0.2f, 0.9f, 0.8f))
                .setScale(0.5f, 0.25f)
                .setOutputHeight(480)
                .setRotationDegrees(90)
                .setAudioSource(audio)
                .build();

        assertEquals(1_000, edits.getStartMs());
        assertEquals(4_000, edits.getEndMs());
        assertEquals(new RectF(0.1f, 0.2f, 0.9f, 0.8f), edits.getCrop());
        assertEquals(0.5f, edits.getScaleX(), 0f);
        assertEquals(0.25f, edits.getScaleY(), 0f);
        assertEquals(480, edits.getOutputHeight());
        assertEquals(90, edits.getRotationDegrees());
        assertFalse(edits.isAudioRemoved());
        assertEquals(audio, edits.getAudioSource());
    }

    @Test
    public void theCropIsCopiedOnTheWayInAndOut() {
        RectF crop = new RectF(0.1f, 0.1f, 0.9f, 0.9f);
        VideoEdits.Builder builder = new VideoEdits.Builder().setCrop(crop);

        crop.set(0f, 0f, 1f, 1f);
        VideoEdits edits = builder.build();
        assertEquals(new RectF(0.1f, 0.1f, 0.9f, 0.9f), edits.getCrop());

        RectF read = edits.getCrop();
        read.set(0f, 0f, 1f, 1f);
        assertEquals(new RectF(0.1f, 0.1f, 0.9f, 0.9f), edits.getCrop());
    }

    @Test
    public void theCropCanBeCleared() {
        VideoEdits edits = new VideoEdits.Builder()
                .setCrop(new RectF(0.1f, 0.1f, 0.9f, 0.9f))
                .setCrop(null)
                .build();

        assertNull(edits.getCrop());
    }

    @Test
    public void rotationIsNormalizedIntoOneTurn() {
        assertEquals(270, new VideoEdits.Builder().setRotationDegrees(-90).build().getRotationDegrees());
        assertEquals(90, new VideoEdits.Builder().setRotationDegrees(450).build().getRotationDegrees());
        assertEquals(0, new VideoEdits.Builder().setRotationDegrees(360).build().getRotationDegrees());
    }

    @Test
    public void audioCanBeRemoved() {
        VideoEdits edits = new VideoEdits.Builder().setAudioRemoved(true).build();

        assertTrue(edits.isAudioRemoved());
        assertNull(edits.getAudioSource());
    }

    @Test
    public void removingAndReplacingTheAudioIsContradictory() {
        VideoEdits.Builder builder = new VideoEdits.Builder()
                .setAudioRemoved(true)
                .setAudioSource(new File("music.m4a"));

        try {
            builder.build();
            fail("Expected removing and replacing the audio to be rejected");
        } catch (IllegalStateException expected) {
            // Expected.
        }
    }

    @Test
    public void aClipCannotStartBeforeTheRecording() {
        assertRejected(new VideoEdits.Builder().setTimeRangeMs(-1, 1_000));
    }

    @Test
    public void aClipCannotEndBeforeItStarts() {
        assertRejected(new VideoEdits.Builder().setTimeRangeMs(4_000, 1_000));
        assertRejected(new VideoEdits.Builder().setTimeRangeMs(1_000, 1_000));
    }

    @Test
    public void aClipCanRunToTheEndOfTheRecording() {
        VideoEdits edits = new VideoEdits.Builder()
                .setTimeRangeMs(1_000, VideoEdits.UNSET_TIME_MS)
                .build();

        assertEquals(1_000, edits.getStartMs());
        assertEquals(VideoEdits.UNSET_TIME_MS, edits.getEndMs());
    }

    @Test
    public void aCropMustBeANonEmptyPartOfTheFrame() {
        assertRejected(new VideoEdits.Builder().setCrop(new RectF(-0.1f, 0f, 1f, 1f)));
        assertRejected(new VideoEdits.Builder().setCrop(new RectF(0f, -0.1f, 1f, 1f)));
        assertRejected(new VideoEdits.Builder().setCrop(new RectF(0f, 0f, 1.1f, 1f)));
        assertRejected(new VideoEdits.Builder().setCrop(new RectF(0f, 0f, 1f, 1.1f)));
        assertRejected(new VideoEdits.Builder().setCrop(new RectF(0.9f, 0f, 0.1f, 1f)));
        assertRejected(new VideoEdits.Builder().setCrop(new RectF(0f, 0.9f, 1f, 0.1f)));
    }

    @Test
    public void theWholeFrameIsAValidCrop() {
        VideoEdits edits = new VideoEdits.Builder().setCrop(new RectF(0f, 0f, 1f, 1f)).build();

        assertEquals(new RectF(0f, 0f, 1f, 1f), edits.getCrop());
    }

    @Test
    public void scaleMustBePositiveAndFinite() {
        assertRejected(new VideoEdits.Builder().setScale(0f, 1f));
        assertRejected(new VideoEdits.Builder().setScale(1f, -1f));
        assertRejected(new VideoEdits.Builder().setScale(Float.NaN, 1f));
        assertRejected(new VideoEdits.Builder().setScale(1f, Float.POSITIVE_INFINITY));
    }

    @Test
    public void anOutputHeightMustBePositive() {
        assertRejected(new VideoEdits.Builder().setOutputHeight(0));
        assertRejected(new VideoEdits.Builder().setOutputHeight(-2));
    }

    @Test
    public void theNewEditsDefaultToNothing() {
        VideoEdits edits = new VideoEdits.Builder().build();

        assertTrue(edits.getClips().isEmpty());
        assertEquals(0, edits.getCrossfadeMs());
        assertEquals(1f, edits.getSpeed(), 0f);
        assertNull(edits.getBackgroundMusic());
        assertEquals(1f, edits.getBackgroundMusicVolume(), 0f);
        assertTrue(edits.getOverlays().isEmpty());
        assertEquals(0f, edits.getOverlayCanvasWidth(), 0f);
    }

    @Test
    public void clipsAreJoinedInTheOrderTheyWereAdded() {
        File second = new File("second.mp4");
        File third = new File("third.mp4");

        VideoEdits edits = new VideoEdits.Builder()
                .addClip(second, 500, 2_500)
                .addClip(third, 0, VideoEdits.UNSET_TIME_MS)
                .setCrossfadeMs(300)
                .build();

        assertEquals(2, edits.getClips().size());
        assertEquals(second, edits.getClips().get(0).getFile());
        assertEquals(500, edits.getClips().get(0).getStartMs());
        assertEquals(2_500, edits.getClips().get(0).getEndMs());
        assertEquals(third, edits.getClips().get(1).getFile());
        assertEquals(VideoEdits.UNSET_TIME_MS, edits.getClips().get(1).getEndMs());
        assertEquals(300, edits.getCrossfadeMs());
    }

    @Test
    public void aClipHasTheSameRulesAsTheRecording() {
        assertRejected(new VideoEdits.Builder().addClip(new File("a.mp4"), -1, 100));
        assertRejected(new VideoEdits.Builder().addClip(new File("a.mp4"), 100, 100));
        assertRejected(new VideoEdits.Builder().setCrossfadeMs(-1));
    }

    @Test
    public void theClipsCannotBeChangedOnceBuilt() {
        VideoEdits.Builder builder = new VideoEdits.Builder().addClip(new File("a.mp4"), 0, 100);
        VideoEdits edits = builder.build();
        builder.addClip(new File("b.mp4"), 0, 100);

        assertEquals(1, edits.getClips().size());
        try {
            edits.getClips().clear();
            fail("Expected the clips to be unmodifiable");
        } catch (UnsupportedOperationException expected) {
            // Expected.
        }
    }

    @Test
    public void aSpeedIsKeptWithinWhatSoundCanBeStretchedTo() {
        assertEquals(2f, new VideoEdits.Builder().setSpeed(2f).build().getSpeed(), 0f);
        assertEquals(VideoEdits.MIN_SPEED,
                new VideoEdits.Builder().setSpeed(VideoEdits.MIN_SPEED).build().getSpeed(), 0f);
        assertRejected(new VideoEdits.Builder().setSpeed(0f));
        assertRejected(new VideoEdits.Builder().setSpeed(VideoEdits.MAX_SPEED * 2));
        assertRejected(new VideoEdits.Builder().setSpeed(Float.NaN));
    }

    @Test
    public void musicGoesUnderTheRecordedSoundAtAVolume() {
        File music = new File("music.m4a");

        VideoEdits edits = new VideoEdits.Builder().setBackgroundMusic(music, 0.3f).build();

        assertEquals(music, edits.getBackgroundMusic());
        assertEquals(0.3f, edits.getBackgroundMusicVolume(), 0f);
        assertRejected(new VideoEdits.Builder().setBackgroundMusic(music, 1.5f));
        assertRejected(new VideoEdits.Builder().setBackgroundMusic(music, -0.1f));
    }

    @Test
    public void musicNeedsTheRecordedSoundToGoUnder() {
        File music = new File("music.m4a");

        for (VideoEdits.Builder builder : new VideoEdits.Builder[] {
                new VideoEdits.Builder().setBackgroundMusic(music, 0.5f).setAudioRemoved(true),
                new VideoEdits.Builder().setBackgroundMusic(music, 0.5f)
                        .setAudioSource(new File("other.m4a"))}) {
            try {
                builder.build();
                fail("Expected music over no recorded sound to be rejected");
            } catch (IllegalStateException expected) {
                // Expected.
            }
        }
    }

    @Test
    public void itemsAreDrawnOnACanvasOfASize() {
        Overlay text = Overlay.Builder.text("hi").setCenter(10, 10).build();

        VideoEdits edits = new VideoEdits.Builder()
                .setOverlays(Collections.singletonList(text), 1920, 1080)
                .build();

        assertEquals(1, edits.getOverlays().size());
        assertEquals(text, edits.getOverlays().get(0));
        assertEquals(1920f, edits.getOverlayCanvasWidth(), 0f);
        assertEquals(1080f, edits.getOverlayCanvasHeight(), 0f);
        assertRejected(new VideoEdits.Builder()
                .setOverlays(Collections.singletonList(text), 0, 1080));
    }

    @Test
    public void theVoiceIsKeptAsRecordedUnlessChanged() {
        VideoEdits plain = new VideoEdits.Builder().build();
        assertEquals(CameraView.VOICE_NONE, plain.getVoice());
        assertEquals(1f, plain.getPitch(), 0f);

        VideoEdits changed = new VideoEdits.Builder()
                .setVoice(CameraView.VOICE_ECHO)
                .setPitch(0.75f)
                .build();
        assertEquals(CameraView.VOICE_ECHO, changed.getVoice());
        assertEquals(0.75f, changed.getPitch(), 0f);
    }

    @Test
    public void aPitchStaysWithinAnOctave() {
        assertEquals(CameraView.MAX_PITCH,
                new VideoEdits.Builder().setPitch(CameraView.MAX_PITCH).build().getPitch(), 0f);
        assertRejected(new VideoEdits.Builder().setPitch(CameraView.MAX_PITCH * 1.5f));
        assertRejected(new VideoEdits.Builder().setPitch(CameraView.MIN_PITCH / 2));
        assertRejected(new VideoEdits.Builder().setPitch(Float.NaN));
        assertRejected(new VideoEdits.Builder().setVoice(42));
    }

    @Test
    public void aVoiceNeedsTheRecordedSound() {
        for (VideoEdits.Builder builder : new VideoEdits.Builder[] {
                new VideoEdits.Builder().setVoice(CameraView.VOICE_ROBOT).setAudioRemoved(true),
                new VideoEdits.Builder().setPitch(2f).setAudioSource(new File("music.m4a"))}) {
            try {
                builder.build();
                fail("Expected a voice over no recorded sound to be rejected");
            } catch (IllegalStateException expected) {
                // Expected.
            }
        }
    }

    @Test
    public void theVideoKeepsItsFormatUnlessAsked() {
        VideoEdits plain = new VideoEdits.Builder().build();
        assertEquals(CameraView.VideoCodec.AUTO, plain.getVideoCodec());
        assertEquals(CameraView.VIDEO_BIT_RATE_AUTO, plain.getVideoBitRate());

        VideoEdits asked = new VideoEdits.Builder()
                .setVideoCodec(CameraView.VideoCodec.HEVC)
                .setVideoBitRate(4_000_000)
                .build();
        assertEquals(CameraView.VideoCodec.HEVC, asked.getVideoCodec());
        assertEquals(4_000_000, asked.getVideoBitRate());
    }

    @Test
    public void aNegativeBitRateIsRefused() {
        assertRejected(new VideoEdits.Builder().setVideoBitRate(-1));
    }

    @Test(expected = NullPointerException.class)
    public void aCodecCannotBeNull() {
        new VideoEdits.Builder().setVideoCodec(null);
    }

    @Test
    public void anAudioProcessorIsKept() {
        assertNull(new VideoEdits.Builder().build().getAudioProcessor());
        AudioProcessor app = (samples, offset, count) -> { };
        assertSame(app, new VideoEdits.Builder().setAudioProcessor(app).build()
                .getAudioProcessor());
        assertSame("a replacement is the sound it changes", app, new VideoEdits.Builder()
                .setAudioSource(new File("music.m4a"))
                .setAudioProcessor(app)
                .build().getAudioProcessor());
    }

    @Test
    public void anAudioProcessorNeedsASound() {
        try {
            new VideoEdits.Builder()
                    .setAudioRemoved(true)
                    .setAudioProcessor((samples, offset, count) -> { })
                    .build();
            fail("Expected a processor over no sound to be rejected");
        } catch (IllegalStateException expected) {
            // Expected.
        }
    }

    private static void assertRejected(VideoEdits.Builder builder) {
        try {
            builder.build();
            fail("Expected the edits to be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
