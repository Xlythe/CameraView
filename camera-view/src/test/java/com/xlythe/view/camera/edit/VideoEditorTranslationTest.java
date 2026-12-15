package com.xlythe.view.camera.edit;

import android.graphics.RectF;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.SpeedParameters;
import androidx.media3.common.VideoCompositorSettings;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.ExperimentalApi;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.Crop;
import androidx.media3.effect.OverlayEffect;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.ScaleAndRotateTransformation;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;

import com.google.common.collect.ImmutableList;
import com.xlythe.view.camera.RecordedMotion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import com.xlythe.view.camera.CameraView;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Covers the translation from {@link VideoEdits} into the composition media3 exports. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@OptIn(markerClass = {UnstableApi.class, ExperimentalApi.class})
public class VideoEditorTranslationTest {

    private static final File INPUT = new File("/recordings/clip.mp4");
    private static final File SECOND = new File("/recordings/second.mp4");
    private static final File THIRD = new File("/recordings/third.mp4");

    @Test
    public void anEmptyRequestIsACopyOfTheRecording() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder().build());

        assertEquals(1, composition.sequences.size());
        EditedMediaItemSequence sequence = composition.sequences.get(0);
        assertTrue(sequence.trackTypes.contains(C.TRACK_TYPE_AUDIO));
        assertTrue(sequence.trackTypes.contains(C.TRACK_TYPE_VIDEO));
        assertFalse(sequence.isLooping);

        EditedMediaItem item = onlyItem(composition, 0);
        assertEquals(Uri.fromFile(INPUT), item.mediaItem.localConfiguration.uri);
        assertEquals(MediaItem.ClippingConfiguration.UNSET, item.mediaItem.clippingConfiguration);
        assertFalse(item.removeAudio);
        assertFalse(item.removeVideo);
        assertTrue(item.effects.videoEffects.isEmpty());
        assertTrue(item.effects.audioProcessors.isEmpty());
    }

    @Test
    public void aTimeRangeBecomesAClippingConfiguration() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 4_000)
                .build());

        MediaItem.ClippingConfiguration clipping = onlyItem(composition, 0).mediaItem.clippingConfiguration;
        assertEquals(1_000, clipping.startPositionMs);
        assertEquals(4_000, clipping.endPositionMs);
    }

    @Test
    public void aTimeRangeThatStartsAtTheBeginningStillClipsTheEnd() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(0, 4_000)
                .build());

        MediaItem.ClippingConfiguration clipping = onlyItem(composition, 0).mediaItem.clippingConfiguration;
        assertEquals(0, clipping.startPositionMs);
        assertEquals(4_000, clipping.endPositionMs);
    }

    @Test
    public void anOpenEndedTimeRangeClipsOnlyTheStart() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, VideoEdits.UNSET_TIME_MS)
                .build());

        MediaItem.ClippingConfiguration clipping = onlyItem(composition, 0).mediaItem.clippingConfiguration;
        assertEquals(1_000, clipping.startPositionMs);
        assertEquals(C.TIME_END_OF_SOURCE, clipping.endPositionUs);
    }

    @Test
    public void aCropBecomesTheSameRegionInDeviceCoordinates() {
        // The left half and the top quarter of the frame, which is asymmetric in both axes, so a
        // crop that reached media3 mirrored or with its axes swapped would not survive this.
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setCrop(new RectF(0f, 0f, 0.5f, 0.25f))
                .build());

        ImmutableList<Effect> effects = onlyItem(composition, 0).effects.videoEffects;
        assertEquals(1, effects.size());
        Crop crop = (Crop) effects.get(0);
        assertEquals(new Size(100, 200), crop.configure(200, 800));
    }

    @Test
    public void theWholeFrameIsACropThatDoesNothing() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setCrop(new RectF(0f, 0f, 1f, 1f))
                .build());

        Crop crop = (Crop) onlyItem(composition, 0).effects.videoEffects.get(0);
        assertEquals(new Size(200, 800), crop.configure(200, 800));
    }

    @Test
    public void aClockwiseRotationBecomesACounterClockwiseOne() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setRotationDegrees(90)
                .build());

        ScaleAndRotateTransformation transformation =
                (ScaleAndRotateTransformation) onlyItem(composition, 0).effects.videoEffects.get(0);
        assertEquals(270f, transformation.rotationDegrees, 0f);
        assertEquals(1f, transformation.scaleX, 0f);
        assertEquals(1f, transformation.scaleY, 0f);
    }

    @Test
    public void aScaleIsPassedThroughUntouched() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setScale(0.5f, 0.25f)
                .build());

        ScaleAndRotateTransformation transformation =
                (ScaleAndRotateTransformation) onlyItem(composition, 0).effects.videoEffects.get(0);
        assertEquals(0.5f, transformation.scaleX, 0f);
        assertEquals(0.25f, transformation.scaleY, 0f);
        assertEquals(0f, transformation.rotationDegrees, 0f);
    }

    @Test
    public void scalingOneAxisIsEnoughToTransformTheFrame() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setScale(1f, 0.5f)
                .build());

        ScaleAndRotateTransformation transformation =
                (ScaleAndRotateTransformation) onlyItem(composition, 0).effects.videoEffects.get(0);
        assertEquals(1f, transformation.scaleX, 0f);
        assertEquals(0.5f, transformation.scaleY, 0f);
    }

    @Test
    public void anOutputHeightBecomesAPresentation() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setOutputHeight(480)
                .build());

        ImmutableList<Effect> effects = onlyItem(composition, 0).effects.videoEffects;
        assertEquals(1, effects.size());
        Presentation presentation = (Presentation) effects.get(0);
        assertEquals(480, presentation.configure(1920, 1080).getHeight());
    }

    @Test
    public void theFrameTransformsRunInTheOrderTheyAreDescribedIn() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setCrop(new RectF(0f, 0f, 0.5f, 0.5f))
                .setRotationDegrees(180)
                .setOutputHeight(480)
                .build());

        ImmutableList<Effect> effects = onlyItem(composition, 0).effects.videoEffects;
        assertEquals(3, effects.size());
        assertTrue(effects.get(0) instanceof Crop);
        assertTrue(effects.get(1) instanceof ScaleAndRotateTransformation);
        assertTrue(effects.get(2) instanceof Presentation);
    }

    @Test
    public void removingTheAudioLeavesOneSequence() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setAudioRemoved(true)
                .build());

        assertEquals(1, composition.sequences.size());
        assertTrue(onlyItem(composition, 0).removeAudio);
        // A sequence with sound would have media3 write silence in place of the removed sound.
        assertEquals(ImmutableList.of(C.TRACK_TYPE_VIDEO),
                ImmutableList.copyOf(composition.sequences.get(0).trackTypes));
    }

    @Test
    public void aClipStartingAfterItsRecordingDropsTheSoundsPriming() throws IOException {
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, VideoEdits.UNSET_TIME_MS)
                .build(), primed(44_000));

        VideoEditPriming priming =
                (VideoEditPriming) onlyItem(composition, 0).effects.audioProcessors.get(0);
        assertEquals(44_000, priming.primingUs());
        assertFalse("a clip that runs to the end keeps its length", priming.padsEnd());
    }

    @Test
    public void aClipCutAtBothEndsKeepsItsLength() throws IOException {
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 3_000)
                .build(), primed(44_000));

        VideoEditPriming priming =
                (VideoEditPriming) onlyItem(composition, 0).effects.audioProcessors.get(0);
        assertTrue(priming.padsEnd());
    }

    @Test
    public void aSlowerClipsPrimingPlaysLonger() throws IOException {
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, VideoEdits.UNSET_TIME_MS)
                .setSpeed(0.5f)
                .setVoice(CameraView.VOICE_ROBOT)
                .build(), primed(44_000));

        ImmutableList<AudioProcessor> sound = onlyItem(composition, 0).effects.audioProcessors;
        assertEquals(88_000, ((VideoEditPriming) sound.get(0)).primingUs());
        assertTrue("the voice hears the sound where it plays", sound.size() > 1);
    }

    @Test
    public void aClipFromItsRecordingsStartLeavesThePrimingToMedia3() throws IOException {
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(0, 2_000)
                .build(), primed(44_000));

        assertTrue(onlyItem(composition, 0).effects.audioProcessors.isEmpty());
    }

    @Test
    public void soundThatIsntKeptNeedsNoPriming() throws IOException {
        Composition removed = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, VideoEdits.UNSET_TIME_MS)
                .setAudioRemoved(true)
                .build(), primed(44_000));
        assertTrue(onlyItem(removed, 0).effects.audioProcessors.isEmpty());

        Composition replaced = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, VideoEdits.UNSET_TIME_MS)
                .setAudioSource(new File("/music/track.m4a"))
                .build(), primed(44_000));
        assertTrue(onlyItem(replaced, 0).effects.audioProcessors.isEmpty());
    }

    @Test
    public void replacingTheAudioAddsALoopingAudioOnlySequence() {
        File music = new File("/music/track.m4a");

        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setAudioSource(music)
                .build());

        assertEquals(2, composition.sequences.size());

        EditedMediaItemSequence video = composition.sequences.get(0);
        assertEquals(ImmutableList.of(C.TRACK_TYPE_VIDEO), ImmutableList.copyOf(video.trackTypes));
        assertFalse(video.isLooping);
        assertEquals(Uri.fromFile(INPUT), onlyItem(composition, 0).mediaItem.localConfiguration.uri);

        EditedMediaItemSequence audio = composition.sequences.get(1);
        assertEquals(ImmutableList.of(C.TRACK_TYPE_AUDIO), ImmutableList.copyOf(audio.trackTypes));
        assertTrue(audio.isLooping);

        EditedMediaItem audioItem = onlyItem(composition, 1);
        assertEquals(Uri.fromFile(music), audioItem.mediaItem.localConfiguration.uri);
        assertTrue(audioItem.removeVideo);
    }

    @Test
    public void aTrimAndAReplacementSoundtrackCombine() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 4_000)
                .setAudioSource(new File("/music/track.m4a"))
                .build());

        assertEquals(2, composition.sequences.size());
        assertEquals(1_000, onlyItem(composition, 0).mediaItem.clippingConfiguration.startPositionMs);
        assertEquals(MediaItem.ClippingConfiguration.UNSET,
                onlyItem(composition, 1).mediaItem.clippingConfiguration);
    }

    @Test
    public void clipsAreJoinedInOneSequenceInOrder() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 3_000)
                .addClip(SECOND, 500, 1_500)
                .addClip(THIRD, 0, VideoEdits.UNSET_TIME_MS)
                .setRotationDegrees(90)
                .build());

        assertEquals(1, composition.sequences.size());
        assertEquals(VideoCompositorSettings.DEFAULT, composition.videoCompositorSettings);
        ImmutableList<EditedMediaItem> items = composition.sequences.get(0).editedMediaItems;
        assertEquals(3, items.size());
        assertEquals(Uri.fromFile(INPUT), items.get(0).mediaItem.localConfiguration.uri);
        assertEquals(1_000, items.get(0).mediaItem.clippingConfiguration.startPositionMs);
        assertEquals(Uri.fromFile(SECOND), items.get(1).mediaItem.localConfiguration.uri);
        assertEquals(500, items.get(1).mediaItem.clippingConfiguration.startPositionMs);
        assertEquals(1_500, items.get(1).mediaItem.clippingConfiguration.endPositionMs);
        assertEquals(Uri.fromFile(THIRD), items.get(2).mediaItem.localConfiguration.uri);
        assertEquals(MediaItem.ClippingConfiguration.UNSET,
                items.get(2).mediaItem.clippingConfiguration);
        for (EditedMediaItem item : items) {
            assertTrue("every clip is turned",
                    item.effects.videoEffects.get(0) instanceof ScaleAndRotateTransformation);
            assertTrue("a cut needs no fades", item.effects.audioProcessors.isEmpty());
        }
    }

    @Test
    public void aCrossfadeAlternatesTheClipsBetweenTwoSequences() throws IOException {
        // 2 s of the recording, then the second clip, which runs to its end at 3 s, then 1 s of
        // the third, fading over 0.5 s: they start at 0, 1.5 and 4 s and end at 5 s.
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 3_000)
                .addClip(SECOND, 0, VideoEdits.UNSET_TIME_MS)
                .addClip(THIRD, 2_000, 3_000)
                .setCrossfadeMs(500)
                .build(), file -> {
                    assertEquals("only the clip that runs to its end is read", SECOND, file);
                    return 3_000_000;
                });

        assertEquals(2, composition.sequences.size());
        assertTrue(composition.videoCompositorSettings instanceof VideoEditTimeline);

        ImmutableList<EditedMediaItem> top = composition.sequences.get(0).editedMediaItems;
        assertEquals(3, top.size());
        assertEquals(Uri.fromFile(INPUT), top.get(0).mediaItem.localConfiguration.uri);
        assertGap(2_000_000, top.get(1));
        assertEquals(Uri.fromFile(THIRD), top.get(2).mediaItem.localConfiguration.uri);

        ImmutableList<EditedMediaItem> beneath = composition.sequences.get(1).editedMediaItems;
        assertEquals(3, beneath.size());
        assertGap(1_500_000, beneath.get(0));
        assertEquals(Uri.fromFile(SECOND), beneath.get(1).mediaItem.localConfiguration.uri);
        // media3 would play it as long as it reads the recording, which can be longer than the 3 s
        // it was laid out with, and keep its last picture up past the end.
        assertEquals("the clip that runs to its end ends where it was laid out", 3_000,
                beneath.get(1).mediaItem.clippingConfiguration.endPositionMs);
        assertGap(500_000, beneath.get(2));

        for (EditedMediaItemSequence sequence : composition.sequences) {
            assertTrue(sequence.trackTypes.contains(C.TRACK_TYPE_AUDIO));
            assertTrue(sequence.trackTypes.contains(C.TRACK_TYPE_VIDEO));
            assertFalse(sequence.isLooping);
        }

        VideoEditTimeline timeline = (VideoEditTimeline) composition.videoCompositorSettings;
        assertEquals(5_000_000, timeline.totalUs());
        assertEquals(0.5f, timeline.topOpacityAt(1_750_000), 1e-4f);
    }

    @Test
    public void crossfadedClipsFadeTheirSoundWhereTheyOverlap() throws IOException {
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(0, 2_000)
                .addClip(SECOND, 0, 2_000)
                .setCrossfadeMs(500)
                .build(), file -> {
                    throw new IOException("Nothing runs to its end");
                });

        VideoEditGain first = (VideoEditGain) composition.sequences.get(0).editedMediaItems.get(0)
                .effects.audioProcessors.get(0);
        assertEquals("the first clip does not fade in", 1f, first.gainAt(0), 1e-4f);
        assertEquals(1f, first.gainAt(1_500_000), 1e-4f);
        assertEquals((float) Math.cos(Math.PI / 4), first.gainAt(1_750_000), 1e-4f);

        VideoEditGain second = (VideoEditGain) composition.sequences.get(1).editedMediaItems.get(1)
                .effects.audioProcessors.get(0);
        assertEquals(0f, second.gainAt(0), 1e-4f);
        assertEquals((float) Math.sin(Math.PI / 4), second.gainAt(250_000), 1e-4f);
        assertEquals("the last clip does not fade out", 1f, second.gainAt(1_999_000), 1e-4f);
    }

    @Test
    public void crossfadedClipsUnderReplacementAudioAreVideoAlone() throws IOException {
        File music = new File("/music/track.m4a");

        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(0, 2_000)
                .addClip(SECOND, 0, 2_000)
                .setCrossfadeMs(500)
                .setAudioSource(music)
                .build(), file -> 0);

        assertEquals(3, composition.sequences.size());
        for (int i = 0; i < 2; i++) {
            EditedMediaItemSequence video = composition.sequences.get(i);
            assertEquals(ImmutableList.of(C.TRACK_TYPE_VIDEO), ImmutableList.copyOf(video.trackTypes));
            for (EditedMediaItem item : video.editedMediaItems) {
                assertTrue(item.effects.audioProcessors.isEmpty());
            }
        }
        assertTrue(composition.sequences.get(2).isLooping);
        assertEquals(Uri.fromFile(music), onlyItem(composition, 2).mediaItem.localConfiguration.uri);
    }

    @Test
    public void aCrossfadeWithNothingToJoinIsACopy() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setCrossfadeMs(500)
                .build());

        assertEquals(1, composition.sequences.size());
        assertEquals(VideoCompositorSettings.DEFAULT, composition.videoCompositorSettings);
    }

    @Test
    public void aSpeedChangesEveryClipsPaceAndKeepsItsPitch() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .addClip(SECOND, 0, 1_000)
                .setSpeed(2f)
                .build());

        for (EditedMediaItem item : composition.sequences.get(0).editedMediaItems) {
            SpeedParameters speed = item.speedParameters;
            assertTrue(speed.shouldMaintainPitch);
            assertEquals(2f, speed.speedProvider.getSpeed(0), 0f);
            assertEquals(2f, speed.speedProvider.getSpeed(5_000_000), 0f);
            assertEquals(C.TIME_UNSET, speed.speedProvider.getNextSpeedChangeTimeUs(0));
        }
    }

    @Test
    public void theRecordedPaceNeedsNoSpeedChange() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder().build());

        assertEquals(SpeedParameters.DEFAULT, onlyItem(composition, 0).speedParameters);
    }

    @Test
    public void aSpeedShortensTheCrossfadedClips() throws IOException {
        // Two 4 s clips at double speed play for 2 s each, so a 0.5 s fade starts at 1.5 s.
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(0, 4_000)
                .addClip(SECOND, 0, 4_000)
                .setCrossfadeMs(500)
                .setSpeed(2f)
                .build(), file -> 0);

        assertGap(1_500_000, composition.sequences.get(1).editedMediaItems.get(0));
        assertEquals(3_500_000,
                ((VideoEditTimeline) composition.videoCompositorSettings).totalUs());
    }

    @Test
    public void musicIsALoopingSequenceAtAVolumeUnderTheRecordedSound() {
        File music = new File("/music/track.m4a");

        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setBackgroundMusic(music, 0.25f)
                .build());

        assertEquals(2, composition.sequences.size());
        EditedMediaItemSequence recording = composition.sequences.get(0);
        assertTrue("the recorded sound is kept", recording.trackTypes.contains(C.TRACK_TYPE_AUDIO));
        assertFalse(onlyItem(composition, 0).removeAudio);

        EditedMediaItemSequence audio = composition.sequences.get(1);
        assertEquals(ImmutableList.of(C.TRACK_TYPE_AUDIO), ImmutableList.copyOf(audio.trackTypes));
        assertTrue(audio.isLooping);
        EditedMediaItem musicItem = onlyItem(composition, 1);
        assertEquals(Uri.fromFile(music), musicItem.mediaItem.localConfiguration.uri);
        assertTrue(musicItem.removeVideo);
        VideoEditGain gain = (VideoEditGain) musicItem.effects.audioProcessors.get(0);
        assertEquals(0.25f, gain.gainAt(0), 0f);
        assertEquals(0.25f, gain.gainAt(600_000_000), 0f);
    }

    @Test
    public void musicAtItsOwnVolumeIsMixedAsItIs() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setBackgroundMusic(new File("/music/track.m4a"), 1f)
                .build());

        assertTrue(onlyItem(composition, 1).effects.audioProcessors.isEmpty());
    }

    @Test
    public void itemsAreDrawnOverTheWholeComposition() throws IOException {
        Overlay text = Overlay.Builder.text("caption").setCenter(960, 900).build();

        Composition composition = VideoEditor.toComposition(RuntimeEnvironment.getApplication(),
                INPUT, new VideoEdits.Builder()
                        .setOverlays(Collections.singletonList(text), 1920, 1080)
                        .build(), file -> 0);

        assertEquals(1, composition.effects.videoEffects.size());
        assertTrue(composition.effects.videoEffects.get(0) instanceof OverlayEffect);
        assertTrue(composition.effects.audioProcessors.isEmpty());
        assertTrue("the clips are untouched", onlyItem(composition, 0).effects.videoEffects.isEmpty());
    }

    @Test
    public void noItemsLeaveTheCompositionWithoutEffects() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder().build());

        assertEquals(Effects.EMPTY.videoEffects, composition.effects.videoEffects);
    }

    @Test
    public void itemsCannotBeReadWithoutAContext() {
        VideoEdits edits = new VideoEdits.Builder()
                .setOverlays(Collections.singletonList(Overlay.Builder.text("x").build()), 10, 10)
                .build();

        assertThrows(IllegalStateException.class, () -> VideoEditor.toComposition(INPUT, edits));
    }

    @Test
    public void aClipLengthThatCannotBeReadFailsTheTranslation() {
        VideoEdits edits = new VideoEdits.Builder()
                .addClip(SECOND, 0, VideoEdits.UNSET_TIME_MS)
                .setCrossfadeMs(500)
                .build();

        assertThrows(IOException.class, () -> VideoEditor.toComposition(null, INPUT, edits,
                file -> {
                    throw new IOException("unreadable");
                }));
    }

    @Test
    public void aVoiceIsAnAudioProcessorOnTheRecording() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setVoice(CameraView.VOICE_PHONE)
                .build());

        ImmutableList<AudioProcessor> processors = onlyItem(composition, 0).effects.audioProcessors;
        assertEquals(1, processors.size());
        assertTrue(processors.get(0) instanceof VideoEditVoices.Phone);
        assertTrue("the picture is untouched",
                onlyItem(composition, 0).effects.videoEffects.isEmpty());
    }

    @Test
    public void aPitchIsShiftedBeforeTheVoiceIsChanged() throws Exception {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setPitch(1.5f)
                .setVoice(CameraView.VOICE_ROBOT)
                .build());

        ImmutableList<AudioProcessor> processors = onlyItem(composition, 0).effects.audioProcessors;
        assertEquals(2, processors.size());
        SonicAudioProcessor pitch = (SonicAudioProcessor) processors.get(0);
        pitch.configure(new AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT));
        assertTrue("Sonic has a pitch to shift", pitch.isActive());
        assertEquals("and keeps the pace", 1_000_000, pitch.getPlayoutDuration(1_000_000));
        assertTrue(processors.get(1) instanceof VideoEditVoices.Robot);
    }

    @Test
    public void theRecordedVoiceNeedsNoProcessors() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setPitch(1f)
                .setVoice(CameraView.VOICE_NONE)
                .build());

        assertTrue(onlyItem(composition, 0).effects.audioProcessors.isEmpty());
    }

    @Test
    public void aVoiceChangesEveryClipBeforeItsCrossfade() throws IOException {
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(0, 2_000)
                .addClip(SECOND, 0, 2_000)
                .setCrossfadeMs(500)
                .setVoice(CameraView.VOICE_ECHO)
                .build(), file -> 0);

        ImmutableList<AudioProcessor> first =
                composition.sequences.get(0).editedMediaItems.get(0).effects.audioProcessors;
        ImmutableList<AudioProcessor> second =
                composition.sequences.get(1).editedMediaItems.get(1).effects.audioProcessors;
        for (ImmutableList<AudioProcessor> processors : ImmutableList.of(first, second)) {
            assertEquals(2, processors.size());
            assertTrue(processors.get(0) instanceof VideoEditVoices.Echo);
            assertTrue("the echo fades with its clip", processors.get(1) instanceof VideoEditGain);
        }
        assertNotSame("each clip has an echo of its own", first.get(0), second.get(0));
    }

    @Test
    public void aPitchGoesWithASpeedChange() throws Exception {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setSpeed(2f)
                .setPitch(2f)
                .build());

        EditedMediaItem item = onlyItem(composition, 0);
        assertEquals(2f, item.speedParameters.speedProvider.getSpeed(0), 0f);
        assertTrue("the speed alone keeps the pitch", item.speedParameters.shouldMaintainPitch);
        SonicAudioProcessor pitch = (SonicAudioProcessor) item.effects.audioProcessors.get(0);
        pitch.configure(new AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT));
        assertTrue(pitch.isActive());
        assertEquals("the pitch keeps the new pace", 500_000, pitch.getPlayoutDuration(500_000));
    }

    @Test
    public void aVoiceLeavesTheMusicAlone() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setBackgroundMusic(new File("/music/track.m4a"), 1f)
                .setVoice(CameraView.VOICE_ROBOT)
                .build());

        assertTrue(onlyItem(composition, 0).effects.audioProcessors.get(0)
                instanceof VideoEditVoices.Robot);
        assertTrue(onlyItem(composition, 1).effects.audioProcessors.isEmpty());
    }

    /**
     * The app's audio processor runs once on the whole export, after the clips' voices and the
     * crossfade are mixed with the music, never on a clip of its own.
     */
    @Test
    public void anAudioProcessorHearsTheMixedSound() throws IOException {
        com.xlythe.view.camera.AudioProcessor app = (samples, offset, count) -> { };
        Composition composition = VideoEditor.toComposition(null, INPUT, new VideoEdits.Builder()
                .addClip(SECOND, 0, 2000)
                .setCrossfadeMs(500)
                .setVoice(CameraView.VOICE_ECHO)
                .setBackgroundMusic(new File("/music/track.m4a"), 0.5f)
                .setAudioProcessor(app)
                .build(), file -> 3_000_000);

        assertEquals(1, composition.effects.audioProcessors.size());
        VideoEditAudioProcessor processor =
                (VideoEditAudioProcessor) composition.effects.audioProcessors.get(0);
        assertSame(app, processor.getProcessor());
        assertTrue(composition.effects.videoEffects.isEmpty());
        for (EditedMediaItemSequence sequence : composition.sequences) {
            for (EditedMediaItem item : sequence.editedMediaItems) {
                for (AudioProcessor each : item.effects.audioProcessors) {
                    assertFalse("a clip runs it on its own",
                            each instanceof VideoEditAudioProcessor);
                }
            }
        }
    }

    @Test
    public void anAudioProcessorGoesBesideTheItemsDrawnOver() throws IOException {
        com.xlythe.view.camera.AudioProcessor app = (samples, offset, count) -> { };
        Composition composition = VideoEditor.toComposition(RuntimeEnvironment.getApplication(),
                INPUT, new VideoEdits.Builder()
                        .setOverlays(Collections.singletonList(
                                Overlay.Builder.text("caption").build()), 1920, 1080)
                        .setAudioProcessor(app)
                        .build(), file -> 0);

        assertTrue(composition.effects.videoEffects.get(0) instanceof OverlayEffect);
        assertSame(app, ((VideoEditAudioProcessor) composition.effects.audioProcessors.get(0))
                .getProcessor());
    }

    @Test
    public void noAudioProcessorLeavesTheSoundAlone() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setVoice(CameraView.VOICE_ROBOT)
                .build());

        assertTrue(composition.effects.audioProcessors.isEmpty());
    }

    private static void assertGap(long durationUs, EditedMediaItem item) {
        assertNull("a gap has no media", item.mediaItem.localConfiguration);
        assertEquals(durationUs, item.durationUs);
    }

    /**
     * Steadying runs first on each recording, joined clips too, with the clip's own file, start
     * and speed, so the crop and the turn after it work on the steadied frame.
     */
    @Test
    public void steadyingRunsFirstOnEachRecording() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 3_000)
                .addClip(SECOND, 500, 1_500)
                .setCrop(new RectF(0f, 0f, 0.5f, 0.25f))
                .setSpeed(2f)
                .setStabilized(true)
                .build());

        ImmutableList<EditedMediaItem> items = composition.sequences.get(0).editedMediaItems;
        assertEquals(2, items.size());
        File[] files = {INPUT, SECOND};
        long[] startsUs = {1_000_000, 500_000};
        for (int i = 0; i < items.size(); i++) {
            ImmutableList<Effect> effects = items.get(i).effects.videoEffects;
            assertEquals(2, effects.size());
            StabilizeEffect steadying = (StabilizeEffect) effects.get(0);
            assertEquals(files[i], steadying.getFile());
            assertEquals(startsUs[i], steadying.getStartUs());
            assertEquals(2f, steadying.getSpeed(), 0f);
            assertTrue(effects.get(1) instanceof Crop);
        }

        // Without it, nothing is steadied.
        for (Effect effect : onlyItem(VideoEditor.toComposition(INPUT,
                new VideoEdits.Builder().setRotationDegrees(90).build()), 0)
                .effects.videoEffects) {
            assertFalse(effect instanceof StabilizeEffect);
        }
    }

    /**
     * Each recording's steadying knows where its clip ends, for its frames to be measured up to
     * where it has no matching track, or that it runs to the end of the recording.
     */
    @Test
    public void steadyingKnowsWhereEachClipEnds() {
        Composition composition = VideoEditor.toComposition(INPUT, new VideoEdits.Builder()
                .setTimeRangeMs(1_000, 3_000)
                .addClip(SECOND, 500, VideoEdits.UNSET_TIME_MS)
                .setStabilized(true)
                .build());

        ImmutableList<EditedMediaItem> items = composition.sequences.get(0).editedMediaItems;
        assertEquals(2, items.size());
        long[] endsUs = {3_000_000, Long.MAX_VALUE};
        for (int i = 0; i < items.size(); i++) {
            StabilizeEffect steadying =
                    (StabilizeEffect) items.get(i).effects.videoEffects.get(0);
            assertEquals(endsUs[i], steadying.getEndUs());
        }
    }

    /**
     * setStabilized alone steadies a recording without a motion track, such as one from another
     * camera app, from its own frames.
     */
    @Test
    public void aRecordingWithoutATrackIsSteadiedFromItsFrames() {
        assertTrue(onlyItem(VideoEditor.toComposition(INPUT,
                new VideoEdits.Builder().setStabilized(true).build()), 0)
                .effects.videoEffects.get(0) instanceof StabilizeEffect);

        assertFalse(StabilizeEffect.steadiesFromTrack(null, -1, null));
    }

    /** A recording whose motion track matches its frames is steadied from the track. */
    @Test
    public void aRecordingWithAMatchingTrackIsSteadiedFromIt() {
        RecordedMotion motion = recordedMotion();
        int turn = StabilizeEffect.arrivalTurn(motion, 1920, 1080);

        assertEquals(0, turn);
        assertTrue(StabilizeEffect.steadiesFromTrack(motion, turn,
                new MotionSync.Result(2_000, 0.9, 1, true, null)));
    }

    /**
     * A recording whose gyroscope doesn't match its frames is steadied from its frames, as one
     * with no track is, where it used to be left as it was. So is one whose frames arrive in a
     * shape its track's picture doesn't turn to.
     */
    @Test
    public void aTrackThatDoesNotMatchFallsBackToTheFrames() {
        RecordedMotion motion = recordedMotion();

        assertFalse(StabilizeEffect.steadiesFromTrack(motion, 0,
                new MotionSync.Result(0, 0.2, 1, false, "the camera hardly moved")));
        assertFalse(StabilizeEffect.steadiesFromTrack(motion,
                StabilizeEffect.arrivalTurn(motion, 640, 480), null));
    }

    /** A landscape recording's motion track, standing still. */
    private static RecordedMotion recordedMotion() {
        return RecordedMotion.of(new long[] {0, 5_000}, new double[][] {{0, 0, 0}, {0, 0, 0}},
                new long[] {0, 33_333, 66_666}, 1, 1920, 1080, 0, 27, false, false);
    }

    /** Recordings 4 s long whose sound starts with [primingUs] of priming. */
    private static VideoEditor.Durations primed(long primingUs) {
        return new VideoEditor.Durations() {
            @Override
            public long durationUs(@NonNull File file) {
                return 4_000_000;
            }

            @Override
            public long soundPrimingUs(@NonNull File file) {
                return primingUs;
            }
        };
    }

    private static EditedMediaItem onlyItem(Composition composition, int sequence) {
        ImmutableList<EditedMediaItem> items = composition.sequences.get(sequence).editedMediaItems;
        assertEquals(1, items.size());
        return items.get(0);
    }
}
