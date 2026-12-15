package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.RectF;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.IntRange;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.media3.common.C;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.SpeedParameters;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.audio.SpeedProvider;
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
import com.google.common.collect.ImmutableSet;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.SoundPriming;
import com.xlythe.view.camera.TransformMath;
import com.xlythe.view.camera.VideoDescription;
import com.xlythe.view.camera.VideoFormats;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Applies a {@link VideoEdits} to a video that has already been recorded, writing the result to a
 * second file and leaving the original alone.
 *
 * <p>A fire-once class, like the players in this library: construct one per export, {@link
 * #start()} it, and the result arrives on the main thread through an {@link
 * OnVideoEditedListener}. {@link #cancel()} abandons an export in progress, and reports nothing.
 * Start and cancel on the main thread, which is the one the export itself is driven from.</p>
 *
 * <p>An HDR recording stays HDR, with its transfer and 10-bit colour, where the device can
 * encode it, and is tone mapped to standard range where it cannot. A 360° recording stays one
 * when the edits keep its whole frame the same way up. What the encoder leaves out of the edited
 * file's description of its picture, its spherical projection and HDR colour boxes, is copied
 * back from the recording before the result is reported.</p>
 *
 * <pre>{@code
 * VideoEditor editor = new VideoEditor(context, recording, clip, new VideoEdits.Builder()
 *         .setTimeRangeMs(1000, 4000)
 *         .setRotationDegrees(90)
 *         .build());
 * editor.setOnVideoEditedListener(listener);
 * editor.start();
 * }</pre>
 */
@RequiresApi(23)
@OptIn(markerClass = UnstableApi.class)
public class VideoEditor {
    private static final String TAG = VideoEditor.class.getSimpleName();

    /** What {@link #getProgress()} says when the export can't say how far it's got. */
    public static final int PROGRESS_UNKNOWN = -1;

    /** Delivers the result on the main thread, where the rest of the library's callbacks land. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /** Reads the items drawn over the video, or null where there are none to read. */
    @Nullable private final Context mContext;
    /**
     * Where the recordings are read before an export, and the recording's description copied into
     * the edited file after it, off the main thread.
     */
    private final Executor mBackground;

    private final File mInput;
    private final File mOutput;
    private final VideoEdits mEdits;
    private final Exporter mExporter;
    /** Reads how long each clip lasts, for a crossfade. */
    private final Durations mDurations;

    @Nullable private OnVideoEditedListener mOnVideoEditedListener;

    /** True once {@link #start()} has been called, whether or not the export is still running. */
    private boolean mStarted;

    /** True while an export is in flight, so a cancel after one finished does nothing. */
    private boolean mRunning;

    // Both arms check mRunning first, so an export that reports back after it was cancelled is
    // dropped rather than handed to a listener that has stopped expecting it.
    private final Exporter.Callback mCallback = new Exporter.Callback() {
        @Override
        public void onCompleted(@Nullable String videoMimeType) {
            if (!mRunning) {
                return;
            }
            CameraView.VideoCodec codec = VideoFormats.codecOf(videoMimeType);
            mBackground.execute(() -> {
                describePicture(mInput, mOutput, mEdits);
                mMainHandler.post(() -> {
                    // A cancel while the description was being copied reports nothing.
                    if (!mRunning) {
                        return;
                    }
                    mRunning = false;
                    OnVideoEditedListener listener = mOnVideoEditedListener;
                    if (listener != null) {
                        listener.onVideoEdited(mOutput, codec);
                    }
                });
            });
        }

        @Override
        public void onFailed(Exception exception) {
            if (!mRunning) {
                return;
            }
            Log.w(TAG, "Failed to edit " + mInput, exception);
            onFailure(exception);
        }
    };

    /**
     * @param input the recording to read, which is never written to
     * @param output where to write the edited video, overwritten if it already exists
     * @param edits what to change
     */
    public VideoEditor(Context context, File input, File output, VideoEdits edits) {
        this(context.getApplicationContext(), input, output, edits,
                new TransformerExporter(context, VideoFormats.mimeType(edits.getVideoCodec()),
                        edits.getVideoBitRate()),
                VideoEditor::readDurationUs, BACKGROUND);
    }

    @VisibleForTesting
    VideoEditor(File input, File output, VideoEdits edits, Exporter exporter) {
        this(null, input, output, edits, exporter, VideoEditor::readDurationUs, Runnable::run);
    }

    @VisibleForTesting
    VideoEditor(File input, File output, VideoEdits edits, Exporter exporter,
            Executor background) {
        this(null, input, output, edits, exporter, VideoEditor::readDurationUs, background);
    }

    @VisibleForTesting
    VideoEditor(@Nullable Context context, File input, File output, VideoEdits edits,
            Exporter exporter, Durations durations) {
        this(context, input, output, edits, exporter, durations, Runnable::run);
    }

    @VisibleForTesting
    VideoEditor(@Nullable Context context, File input, File output, VideoEdits edits,
            Exporter exporter, Durations durations, Executor background) {
        this.mContext = context;
        this.mInput = input;
        this.mOutput = output;
        this.mEdits = edits;
        this.mExporter = exporter;
        this.mDurations = durations;
        this.mBackground = background;
        exporter.setCallback(mCallback);
    }

    /** One thread for every editor's file work, which is brief and rare. */
    private static final Executor BACKGROUND = Executors.newSingleThreadExecutor();

    public void setOnVideoEditedListener(@Nullable OnVideoEditedListener listener) {
        mOnVideoEditedListener = listener;
    }

    @Nullable
    public OnVideoEditedListener getOnVideoEditedListener() {
        return mOnVideoEditedListener;
    }

    /** Begins the export. Call once; a second call is ignored. */
    @UiThread
    public void start() {
        if (mStarted) {
            Log.w(TAG, "VideoEditor cannot be started more than once");
            return;
        }
        mStarted = true;

        List<File> inputs = new ArrayList<>();
        inputs.add(mInput);
        for (VideoEdits.Clip clip : mEdits.getClips()) {
            inputs.add(clip.getFile());
        }
        for (File input : inputs) {
            if (!input.exists()) {
                // The exporter would reach the same conclusion, but only after opening the file
                // on one of its own threads, which puts the failure a long way from the mistake.
                Log.w(TAG, "Cannot edit " + input + ", there is no such file");
                onFailure(new FileNotFoundException(input.getAbsolutePath()));
                return;
            }
        }

        mRunning = true;
        mBackground.execute(this::compose);
    }

    /** Reads what the export needs from the recordings, then starts it on the main thread. */
    @WorkerThread
    private void compose() {
        Composition composition;
        try {
            composition = toComposition(mContext, mInput, mEdits, mDurations);
        } catch (IOException e) {
            Log.w(TAG, "Cannot time the clips of " + mInput, e);
            onMain(() -> {
                // A cancel while the recordings were read reports nothing.
                if (mRunning) {
                    onFailure(e);
                }
            });
            return;
        }
        onMain(() -> {
            // A cancel while the recordings were read starts nothing.
            if (mRunning) {
                mExporter.start(composition, mOutput.getAbsolutePath());
            }
        });
    }

    /** Runs {@code action} on the main thread: at once where this is it, otherwise posted there. */
    private void onMain(@NonNull Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mMainHandler.post(action);
        }
    }

    /** Abandons an export in progress. No callback follows a cancel. */
    @UiThread
    public void cancel() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        mExporter.cancel();
    }

    /** True between {@link #start()} and the callback that ends the export. */
    public boolean isRunning() {
        return mRunning;
    }

    /**
     * How far the export has got, as a percentage, or {@link #PROGRESS_UNKNOWN} where it can't
     * say: before it starts, once it ends, and while media3 is still working out how long the
     * export lasts. Read it as often as a progress bar needs; it asks media3 each time.
     */
    @UiThread
    @IntRange(from = PROGRESS_UNKNOWN, to = 100)
    public int getProgress() {
        return mRunning ? mExporter.getProgress() : PROGRESS_UNKNOWN;
    }

    private void onFailure(@NonNull Exception exception) {
        mRunning = false;
        mMainHandler.post(() -> {
            OnVideoEditedListener listener = mOnVideoEditedListener;
            if (listener != null) {
                listener.onFailure(exception);
            }
        });
    }

    /**
     * How long the priming a clip's sound keeps plays, in microseconds: the priming its recording's
     * sound starts with, at the clip's speed, where the clip starts after its recording does, and
     * otherwise none, as media3 drops it itself.
     */
    private static long primingUs(@NonNull File file, long startMs, @NonNull VideoEdits edits,
            @NonNull Durations durations) {
        if (startMs <= 0) {
            return 0;
        }
        return (long) (durations.soundPrimingUs(file) / edits.getSpeed());
    }

    /** {@link #toComposition(Context, File, VideoEdits, Durations)} with nothing to read. */
    @VisibleForTesting
    static Composition toComposition(File input, VideoEdits edits) {
        try {
            return toComposition(null, input, edits, file -> {
                throw new IOException("No durations to read " + file + " with");
            });
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Copies what the recording says about its picture into the edited file, where the export
     * left it out. A failure leaves the edited file as the export wrote it, which is still the
     * edit asked for.
     */
    @WorkerThread
    @VisibleForTesting
    static void describePicture(File input, File output, VideoEdits edits) {
        if (!edits.getClips().isEmpty()) {
            // Joined clips needn't share the recording's projection or HDR grade, so the edited
            // file is left as the export wrote it rather than claim either for all of it.
            return;
        }
        try {
            VideoDescription.carry(input, output, keepsGeometry(edits));
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to describe the picture of " + output, e);
        }
    }

    /**
     * Whether the edited frames show the whole recorded frame the same way up, as a 360° video's
     * projection needs. A change of size alone keeps it; the edits cannot mirror a frame, and a
     * steadied frame is turned and cropped.
     */
    @VisibleForTesting
    static boolean keepsGeometry(VideoEdits edits) {
        return edits.getCrop() == null && edits.getRotationDegrees() == 0
                && !edits.isStabilized();
    }

    /**
     * Translates the edits into the composition the exporter runs.
     *
     * <p>The recording and the clips joined after it play one after another in one sequence.
     * A crossfade needs two at once, so then they alternate between two sequences laid out by a
     * {@link VideoEditTimeline}, which also tells media3's compositor how to mix them, and each
     * clip's sound fades in and out where it overlaps its neighbours.</p>
     *
     * <p>Replacement audio and music each get a sequence of their own, looped. media3 ends a
     * looping sequence with the longest sequence that is not looping, which here is the video, so
     * either covers the clip whatever its own length. media3 mixes every sequence's sound, so
     * music plays under the recorded sound where a replacement plays alone.</p>
     *
     * <p>Items drawn over the video are an effect on the whole composition, after the sequences
     * are mixed, so they are timed by the output, as an editor's timeline shows it. The app's
     * audio processor is too, so it hears the mixed sound as one.</p>
     *
     * @param context reads the pictures of the items drawn over the video, if there are any
     * @param durations reads how long a clip lasts, if it is crossfaded and runs to its end
     * @throws IOException if a clip's length is needed and cannot be read
     */
    @WorkerThread
    @VisibleForTesting
    static Composition toComposition(@Nullable Context context, File input, VideoEdits edits,
            Durations durations) throws IOException {
        List<VideoEdits.Clip> clips = new ArrayList<>();
        List<File> files = new ArrayList<>();
        files.add(input);
        for (VideoEdits.Clip clip : edits.getClips()) {
            files.add(clip.getFile());
            clips.add(clip);
        }

        boolean replaced = edits.getAudioSource() != null;
        VideoEditTimeline timeline = null;
        // Where each clip ends, in milliseconds, or unset for its recording's end.
        long[] endsMs = new long[files.size()];
        for (int i = 0; i < files.size(); i++) {
            endsMs[i] = i == 0 ? edits.getEndMs() : clips.get(i - 1).getEndMs();
        }
        if (edits.getCrossfadeMs() > 0 && files.size() > 1) {
            long[] durationsUs = new long[files.size()];
            for (int i = 0; i < files.size(); i++) {
                long startMs = i == 0 ? edits.getStartMs() : clips.get(i - 1).getStartMs();
                long endUs = endsMs[i] == VideoEdits.UNSET_TIME_MS
                        ? durations.durationUs(files.get(i)) : endsMs[i] * 1000;
                durationsUs[i] = (long) (Math.max(0, endUs - startMs * 1000) / edits.getSpeed());
                // A clip that runs to its recording's end lasts as long as media3 reads the
                // recording, which counts sound past the movie's end, such as an AAC encoder's
                // padding. The compositor would then hold its last picture past where the clips
                // are laid out, so it ends where the layout says.
                endsMs[i] = endUs / 1000;
            }
            timeline = VideoEditTimeline.of(durationsUs, edits.getCrossfadeMs() * 1000);
        }

        List<EditedMediaItem> items = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            long startMs = i == 0 ? edits.getStartMs() : clips.get(i - 1).getStartMs();
            long endMs = endsMs[i];
            items.add(toVideoItem(files.get(i), startMs, endMs, edits,
                    replaced || edits.isAudioRemoved() ? 0 : primingUs(files.get(i), startMs, edits,
                            durations),
                    timeline == null || replaced || edits.isAudioRemoved()
                            ? ImmutableList.of() : ImmutableList.of(fadesOf(timeline, i))));
        }

        List<EditedMediaItemSequence> sequences = new ArrayList<>();
        if (timeline == null) {
            // A sequence with sound in its tracks gets silence for an item whose sound is removed,
            // so a removal leaves the sequence to its video, as a replacement does.
            sequences.add(replaced || edits.isAudioRemoved()
                    ? EditedMediaItemSequence.withVideoFrom(items)
                    : EditedMediaItemSequence.withAudioAndVideoFrom(items));
        } else {
            ImmutableSet<Integer> trackTypes = replaced || edits.isAudioRemoved()
                    ? ImmutableSet.of(C.TRACK_TYPE_VIDEO)
                    : ImmutableSet.of(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO);
            for (int layer = 0; layer < 2; layer++) {
                EditedMediaItemSequence.Builder sequence =
                        new EditedMediaItemSequence.Builder(trackTypes);
                for (int i = layer; i < items.size(); i += 2) {
                    long gap = timeline.gapBeforeUs(i);
                    if (gap > 0) {
                        sequence.addGap(gap);
                    }
                    sequence.addItem(items.get(i));
                }
                if (timeline.gapAfterUs(layer) > 0) {
                    sequence.addGap(timeline.gapAfterUs(layer));
                }
                sequences.add(sequence.build());
            }
        }

        File audioSource = edits.getAudioSource();
        if (audioSource != null) {
            sequences.add(loopingAudio(audioSource, 1f));
        }
        File music = edits.getBackgroundMusic();
        if (music != null) {
            sequences.add(loopingAudio(music, edits.getBackgroundMusicVolume()));
        }

        Composition.Builder composition = new Composition.Builder(sequences);
        if (timeline != null) {
            composition.setVideoCompositorSettings(timeline);
        }
        // The app's processor hears the export's sound as one, once every sequence is mixed, as
        // a recording's hears the microphone: a crossfade's two clips are never handed to it
        // interleaved.
        ImmutableList<AudioProcessor> sound = edits.getAudioProcessor() == null
                ? ImmutableList.of()
                : ImmutableList.of(new VideoEditAudioProcessor(edits.getAudioProcessor()));
        ImmutableList<Effect> pictures = ImmutableList.of();
        if (!edits.getOverlays().isEmpty()) {
            if (context == null) {
                throw new IllegalStateException("Items over a video need a context to read them");
            }
            pictures = ImmutableList.of(new OverlayEffect(ImmutableList.of(new VideoEditOverlay(
                    context, edits.getOverlays(), edits.getOverlayCanvasWidth(),
                    edits.getOverlayCanvasHeight()))));
        }
        if (!sound.isEmpty() || !pictures.isEmpty()) {
            composition.setEffects(new Effects(sound, pictures));
        }
        return composition.build();
    }

    /** A clip's sound fading in from the clip before it and out into the clip after it. */
    private static AudioProcessor fadesOf(@NonNull VideoEditTimeline timeline, int clip) {
        long fade = timeline.crossfadeUs();
        return new VideoEditGain(1f, clip > 0 ? fade : 0,
                clip < timeline.clipCount() - 1 ? fade : 0, timeline.durationUs(clip));
    }

    /** A sequence of one file's sound, looped, at a volume. */
    private static EditedMediaItemSequence loopingAudio(@NonNull File file, float volume) {
        EditedMediaItem.Builder audio =
                new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(file)))
                        .setRemoveVideo(true);
        if (volume != 1f) {
            audio.setEffects(new Effects(
                    ImmutableList.of(new VideoEditGain(volume, 0, 0, C.TIME_UNSET)),
                    ImmutableList.of()));
        }
        return new EditedMediaItemSequence.Builder(ImmutableSet.of(C.TRACK_TYPE_AUDIO))
                .addItem(audio.build())
                .setIsLooping(true)
                .build();
    }

    // ExperimentalApi for SpeedParameters: media3's stable setSpeed(SpeedProvider) lets the pitch
    // follow the speed, and only SpeedParameters can say to keep it.
    @OptIn(markerClass = {UnstableApi.class, ExperimentalApi.class})
    private static EditedMediaItem toVideoItem(File input, long startMs, long endMs,
            VideoEdits edits, long primingUs, List<AudioProcessor> audioProcessors) {
        MediaItem.Builder mediaItem = new MediaItem.Builder().setUri(Uri.fromFile(input));
        if (startMs > 0 || endMs != VideoEdits.UNSET_TIME_MS) {
            MediaItem.ClippingConfiguration.Builder clipping =
                    new MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(startMs);
            if (endMs != VideoEdits.UNSET_TIME_MS) {
                clipping.setEndPositionMs(endMs);
            }
            mediaItem.setClippingConfiguration(clipping.build());
        }

        // media3 changes the speed before these, so the pitch and the voice work on the sound at
        // its new pace, and a crossfade's fades, timed by the output, come last.
        ImmutableList.Builder<AudioProcessor> sound = ImmutableList.builder();
        if (primingUs > 0) {
            // First, so the voices and fades after it hear the sound where it plays.
            sound.add(new VideoEditPriming(primingUs, endMs != VideoEdits.UNSET_TIME_MS));
        }
        sound.addAll(toVoiceProcessors(edits)).addAll(audioProcessors);
        // Only an explicit removal is expressed here; a replacement restricts the sequence to its
        // video track instead.
        EditedMediaItem.Builder item = new EditedMediaItem.Builder(mediaItem.build())
                .setRemoveAudio(edits.isAudioRemoved())
                .setEffects(new Effects(sound.build(),
                        toVideoEffects(input, startMs, endMs, edits)));
        if (edits.getSpeed() != 1f) {
            // Sonic stretches the sound to the new pace without changing its pitch.
            item.setSpeed(new SpeedParameters(new ConstantSpeed(edits.getSpeed()),
                    /* shouldMaintainPitch= */ true));
        }
        return item.build();
    }

    /**
     * The changes to the recorded voice, in order: the pitch first, so a voice effect such as
     * the robot's hum or the phone's band stays where it is rather than moving with the voice.
     */
    private static ImmutableList<AudioProcessor> toVoiceProcessors(VideoEdits edits) {
        ImmutableList.Builder<AudioProcessor> processors = ImmutableList.builder();
        if (edits.getPitch() != 1f) {
            // Sonic shifts the pitch and stretches the sound back to its own length, so it keeps
            // its pace and stays in step with the picture.
            SonicAudioProcessor pitch = new SonicAudioProcessor();
            pitch.setPitch(edits.getPitch());
            processors.add(pitch);
        }
        AudioProcessor voice = VideoEditVoices.of(edits.getVoice());
        if (voice != null) {
            processors.add(voice);
        }
        return processors.build();
    }

    /**
     * The frame transforms, in the order media3 applies them: steadying first, since it works on
     * the frame as recorded; then the crop, which names a region of the recorded frame, so it has
     * to run before a rotation moves those coordinates; and the output height is measured on the
     * frame that comes out of the rotation.
     *
     * @param input the recording these frames are from
     * @param startMs where the clip of it starts
     * @param endMs where the clip of it ends, or {@link VideoEdits#UNSET_TIME_MS}
     */
    private static ImmutableList<Effect> toVideoEffects(File input, long startMs, long endMs,
            VideoEdits edits) {
        ImmutableList.Builder<Effect> effects = ImmutableList.builder();

        if (edits.isStabilized()) {
            effects.add(new StabilizeEffect(input, startMs * 1000,
                    endMs == VideoEdits.UNSET_TIME_MS ? Long.MAX_VALUE : endMs * 1000,
                    edits.getSpeed()));
        }

        RectF crop = edits.getCrop();
        if (crop != null) {
            // A crop arrives as a fraction of the frame with (0, 0) at the top left; media3
            // crops in normalized device coordinates, with (-1, -1) at the bottom left.
            effects.add(new Crop(
                    toNdcX(crop.left), toNdcX(crop.right), toNdcY(crop.bottom), toNdcY(crop.top)));
        }

        if (edits.getScaleX() != 1f || edits.getScaleY() != 1f || edits.getRotationDegrees() != 0) {
            // The edits count rotation clockwise, as the camera and Exif do; media3 counts it
            // counter clockwise.
            effects.add(new ScaleAndRotateTransformation.Builder()
                    .setScale(edits.getScaleX(), edits.getScaleY())
                    .setRotationDegrees(TransformMath.within360(-edits.getRotationDegrees()))
                    .build());
        }

        if (edits.getOutputHeight() != VideoEdits.UNSET_HEIGHT) {
            effects.add(Presentation.createForHeight(edits.getOutputHeight()));
        }

        return effects.build();
    }

    private static float toNdcX(float fractionOfWidth) {
        return fractionOfWidth * 2f - 1f;
    }

    private static float toNdcY(float fractionOfHeight) {
        return 1f - fractionOfHeight * 2f;
    }

    /**
     * How long a recording lasts, in microseconds, read from the file: by its movie header where
     * it has one, since the platform's reader counts a sound's samples past where its edit ends.
     */
    private static long readDurationUs(@NonNull File file) throws IOException {
        long movieUs = SoundPriming.movieDurationUsOf(file);
        if (movieUs > 0) {
            return movieUs;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String duration =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration == null) {
                throw new IOException(file + " does not say how long it lasts");
            }
            return Long.parseLong(duration) * 1000;
        } catch (RuntimeException e) {
            throw new IOException("Unable to read how long " + file + " lasts", e);
        } finally {
            try {
                retriever.release();
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Unable to release the reader of " + file, e);
            }
        }
    }

    /** One speed throughout a clip. */
    private static final class ConstantSpeed implements SpeedProvider {
        /** How much faster than recorded the clip plays. */
        private final float mSpeed;

        ConstantSpeed(float speed) {
            mSpeed = speed;
        }

        @Override
        public float getSpeed(long timeUs) {
            return mSpeed;
        }

        @Override
        public long getNextSpeedChangeTimeUs(long timeUs) {
            return C.TIME_UNSET;
        }
    }

    /**
     * Reports the edited file, with the same shape as
     * {@link CameraView.OnVideoCapturedListener}. Every method is called on the main thread.
     */
    public interface OnVideoEditedListener {
        void onVideoEdited(File file);
        void onFailure();

        /**
         * Reports the edited file with the codec its video was written in: the one
         * {@link VideoEdits.Builder#setVideoCodec} asked for, or, where this device has no
         * encoder for that one, the one it fell back to. Null where the video is in none of
         * {@link CameraView.VideoCodec}'s codecs, as a VP9 video copied as it was is. The editor
         * calls this in place of {@link #onVideoEdited(File)}, which it calls by default.
         */
        @MainThread
        default void onVideoEdited(@NonNull File file, @Nullable CameraView.VideoCodec codec) {
            onVideoEdited(file);
        }

        /**
         * Reports a failed edit with why it failed: a {@link FileNotFoundException} for a
         * recording or clip that isn't there, and otherwise what media3 or the file reads threw.
         * The editor calls this in place of {@link #onFailure()}, which it calls by default.
         */
        @MainThread
        default void onFailure(@NonNull Exception exception) {
            onFailure();
        }
    }

    /**
     * Reads what laying out a recording needs: how long it lasts, for a crossfade, and the
     * priming its sound starts with, for a clip that starts after it does.
     */
    interface Durations {
        /** The length of a recording, in microseconds. */
        long durationUs(@NonNull File file) throws IOException;

        /**
         * How long the priming the recording's sound starts with lasts, in microseconds; see
         * {@link SoundPriming}.
         */
        default long soundPrimingUs(@NonNull File file) {
            return SoundPriming.durationUsOf(file);
        }
    }

    /**
     * The exporter a {@link VideoEditor} drives.
     *
     * <p>An export needs a decoder, an encoder and a muxer, and none of the three exist off a
     * device, so the editor reaches media3 through this interface and its tests stand in their
     * own exporter instead.</p>
     */
    interface Exporter {
        void setCallback(@NonNull Callback callback);

        void start(@NonNull Composition composition, @NonNull String outputPath);

        void cancel();

        /**
         * How far the export has got, as a percentage, or {@link #PROGRESS_UNKNOWN} where it
         * can't say.
         */
        default int getProgress() {
            return PROGRESS_UNKNOWN;
        }

        interface Callback {
            /** The export finished, its video written in a MIME type, or null where it has none. */
            void onCompleted(@Nullable String videoMimeType);
            void onFailed(Exception exception);
        }
    }
}
