package com.xlythe.view.camera.edit;

import android.graphics.RectF;

import androidx.annotation.FloatRange;
import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.AudioProcessor;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.TransformMath;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * The changes to make to a video that has already been recorded. {@link VideoEditor} applies one.
 */
public final class VideoEdits {
    /** The value of {@link #getEndMs()} when the clip is to run to the end of the recording. */
    public static final long UNSET_TIME_MS = -1;

    /** The value of {@link #getOutputHeight()} when the recording's own height is to be kept. */
    public static final int UNSET_HEIGHT = -1;

    /** The slowest {@link Builder#setSpeed speed}: a quarter of the recorded pace. */
    public static final float MIN_SPEED = 0.25f;

    /** The fastest {@link Builder#setSpeed speed}: four times the recorded pace. */
    public static final float MAX_SPEED = 4f;

    private final long mStartMs;
    private final long mEndMs;
    @Nullable private final RectF mCrop;
    private final float mScaleX;
    private final float mScaleY;
    private final int mOutputHeight;
    private final int mRotationDegrees;
    private final boolean mAudioRemoved;
    @Nullable private final File mAudioSource;
    /** The recordings that follow this one, in order, which cannot be changed. */
    @NonNull private final List<Clip> mClips;
    /** How long each clip fades into the next, in milliseconds, or 0 to cut. */
    private final long mCrossfadeMs;
    /** How much faster than recorded the output plays, where 1 is the recorded pace. */
    private final float mSpeed;
    /** The music mixed under the recorded sound, or null. */
    @Nullable private final File mBackgroundMusic;
    /** How loud the music is, from 0 for silent to 1 for as loud as it was recorded. */
    private final float mBackgroundMusicVolume;
    /** The items drawn over the output, bottom first, which cannot be changed. */
    @NonNull private final List<Overlay> mOverlays;
    /** The size of the canvas the items are placed on, stretched over each frame. */
    private final float mOverlayCanvasWidth;
    private final float mOverlayCanvasHeight;
    /** Whether each recording is steadied, from its recorded motion or else its frames. */
    private final boolean mStabilized;
    /** The effect on the recorded voice. */
    @CameraView.Voice private final int mVoice;
    /** How much higher the recorded sound is pitched, where 1 leaves it alone. */
    private final float mPitch;
    /** The codec the video is written in, or AUTO for the editor's own choice. */
    @NonNull private final CameraView.VideoCodec mVideoCodec;
    /** The bit rate the video is written at, in bits a second, or 0 for the encoder's own. */
    private final int mVideoBitRate;
    /** The app's processor the exported sound goes through, or null for none. */
    @Nullable private final AudioProcessor mAudioProcessor;

    private VideoEdits(@NonNull Builder builder) {
        this.mStartMs = builder.mStartMs;
        this.mEndMs = builder.mEndMs;
        this.mCrop = builder.mCrop == null ? null : new RectF(builder.mCrop);
        this.mScaleX = builder.mScaleX;
        this.mScaleY = builder.mScaleY;
        this.mOutputHeight = builder.mOutputHeight;
        this.mRotationDegrees = builder.mRotationDegrees;
        this.mAudioRemoved = builder.mAudioRemoved;
        this.mAudioSource = builder.mAudioSource;
        this.mClips = Collections.unmodifiableList(new ArrayList<>(builder.mClips));
        this.mCrossfadeMs = builder.mCrossfadeMs;
        this.mSpeed = builder.mSpeed;
        this.mBackgroundMusic = builder.mBackgroundMusic;
        this.mBackgroundMusicVolume = builder.mBackgroundMusicVolume;
        this.mOverlays = Collections.unmodifiableList(new ArrayList<>(builder.mOverlays));
        this.mOverlayCanvasWidth = builder.mOverlayCanvasWidth;
        this.mOverlayCanvasHeight = builder.mOverlayCanvasHeight;
        this.mStabilized = builder.mStabilized;
        this.mVoice = builder.mVoice;
        this.mPitch = builder.mPitch;
        this.mVideoCodec = builder.mVideoCodec;
        this.mVideoBitRate = builder.mVideoBitRate;
        this.mAudioProcessor = builder.mAudioProcessor;
    }

    /** Where the clip starts, in milliseconds from the start of the recording. */
    public long getStartMs() {
        return mStartMs;
    }

    /** Where the clip ends, or {@link #UNSET_TIME_MS} to run to the end of the recording. */
    public long getEndMs() {
        return mEndMs;
    }

    /**
     * The part of each frame to keep, as a fraction of the recorded frame with (0, 0) at its top
     * left corner, or null to keep all of it.
     */
    @Nullable
    public RectF getCrop() {
        return mCrop == null ? null : new RectF(mCrop);
    }

    /** The horizontal scale to apply, where 1 leaves the width alone. */
    public float getScaleX() {
        return mScaleX;
    }

    /** The vertical scale to apply, where 1 leaves the height alone. */
    public float getScaleY() {
        return mScaleY;
    }

    /** The height to scale the output to, or {@link #UNSET_HEIGHT} to keep the recorded one. */
    public int getOutputHeight() {
        return mOutputHeight;
    }

    /** The clockwise rotation to apply, in degrees within [0, 360). */
    public int getRotationDegrees() {
        return mRotationDegrees;
    }

    /** True if the output is to have no audio track. */
    public boolean isAudioRemoved() {
        return mAudioRemoved;
    }

    /** The file whose audio replaces the recorded audio, or null to keep what was recorded. */
    @Nullable
    public File getAudioSource() {
        return mAudioSource;
    }

    /** The recordings joined after this one, in order; empty for this recording alone. */
    @NonNull
    public List<Clip> getClips() {
        return mClips;
    }

    /** How long each clip fades into the next, in milliseconds, or 0 where each cuts. */
    public long getCrossfadeMs() {
        return mCrossfadeMs;
    }

    /** How much faster than recorded the output plays: 1 for the recorded pace. */
    public float getSpeed() {
        return mSpeed;
    }

    /** The music mixed under the recorded sound, or null for none. */
    @Nullable
    public File getBackgroundMusic() {
        return mBackgroundMusic;
    }

    /** How loud the {@link #getBackgroundMusic() music} is, from 0 to 1. */
    public float getBackgroundMusicVolume() {
        return mBackgroundMusicVolume;
    }

    /** The items drawn over the output, bottom first; empty for none. */
    @NonNull
    public List<Overlay> getOverlays() {
        return mOverlays;
    }

    /** The width of the canvas the {@link #getOverlays() items} are placed on, or 0. */
    public float getOverlayCanvasWidth() {
        return mOverlayCanvasWidth;
    }

    /** The height of the canvas the {@link #getOverlays() items} are placed on, or 0. */
    public float getOverlayCanvasHeight() {
        return mOverlayCanvasHeight;
    }

    /**
     * The effect on the recorded voice: {@link CameraView#VOICE_NONE} for the voice as recorded.
     */
    @CameraView.Voice
    public int getVoice() {
        return mVoice;
    }

    /** How much higher the recorded sound is pitched: 1 for its own pitch, 2 an octave up. */
    public float getPitch() {
        return mPitch;
    }

    /**
     * The codec the video is written in: {@link CameraView.VideoCodec#AUTO} for the editor's own
     * choice. See {@link Builder#setVideoCodec}.
     */
    @NonNull
    public CameraView.VideoCodec getVideoCodec() {
        return mVideoCodec;
    }

    /**
     * The bit rate the video is written at, in bits a second, or
     * {@link CameraView#VIDEO_BIT_RATE_AUTO} for the encoder's own. See
     * {@link Builder#setVideoBitRate}.
     */
    @IntRange(from = 0)
    public int getVideoBitRate() {
        return mVideoBitRate;
    }

    /**
     * The processor of the app's own the exported sound goes through, or null for none. See
     * {@link Builder#setAudioProcessor}.
     */
    @Nullable
    public AudioProcessor getAudioProcessor() {
        return mAudioProcessor;
    }

    /** A recording joined after the first, and the part of it to keep. Clips are immutable. */
    /** Whether each recording is steadied; see {@link Builder#setStabilized}. */
    public boolean isStabilized() {
        return mStabilized;
    }

    public static final class Clip {
        /** The recording, which is never written to. */
        @NonNull private final File mFile;
        /** Where the part kept starts, in milliseconds from the start of the recording. */
        private final long mStartMs;
        /** Where it ends, or {@link #UNSET_TIME_MS} to run to the end of the recording. */
        private final long mEndMs;

        private Clip(@NonNull File file, long startMs, long endMs) {
            mFile = file;
            mStartMs = startMs;
            mEndMs = endMs;
        }

        /** The recording, which is never written to. */
        @NonNull
        public File getFile() {
            return mFile;
        }

        /** Where the part kept starts, in milliseconds from the start of the recording. */
        public long getStartMs() {
            return mStartMs;
        }

        /** Where the part kept ends, or {@link #UNSET_TIME_MS} to run to the end. */
        public long getEndMs() {
            return mEndMs;
        }
    }

    public static class Builder {
        private long mStartMs;
        private long mEndMs = UNSET_TIME_MS;
        @Nullable private RectF mCrop;
        private float mScaleX = 1f;
        private float mScaleY = 1f;
        private int mOutputHeight = UNSET_HEIGHT;
        private int mRotationDegrees;
        private boolean mAudioRemoved;
        @Nullable private File mAudioSource;
        @NonNull private final List<Clip> mClips = new ArrayList<>();
        private long mCrossfadeMs;
        private float mSpeed = 1f;
        @Nullable private File mBackgroundMusic;
        private float mBackgroundMusicVolume = 1f;
        @NonNull private List<Overlay> mOverlays = Collections.emptyList();
        private float mOverlayCanvasWidth;
        private float mOverlayCanvasHeight;
        /** Whether each recording is steadied, from its recorded motion or else its frames. */
        private boolean mStabilized;
        @CameraView.Voice private int mVoice = CameraView.VOICE_NONE;
        private float mPitch = 1f;
        /** The codec the video is written in, or AUTO for the editor's own choice. */
        @NonNull private CameraView.VideoCodec mVideoCodec = CameraView.VideoCodec.AUTO;
        /** The bit rate the video is written at, in bits a second, or 0 for the encoder's own. */
        private int mVideoBitRate = CameraView.VIDEO_BIT_RATE_AUTO;
        /** The app's processor the exported sound goes through, or null for none. */
        @Nullable private AudioProcessor mAudioProcessor;

        /**
         * Keeps only the part of the recording between two timestamps.
         *
         * @param startMs where the clip starts, in milliseconds from the start of the recording
         * @param endMs where the clip ends, or {@link VideoEdits#UNSET_TIME_MS} to run to the end
         */
        public Builder setTimeRangeMs(@IntRange(from = 0) long startMs, long endMs) {
            mStartMs = startMs;
            mEndMs = endMs;
            return this;
        }

        /** Keeps only part of each frame, given as a fraction of it with (0, 0) at the top left. */
        public Builder setCrop(@Nullable RectF crop) {
            mCrop = crop == null ? null : new RectF(crop);
            return this;
        }

        /** Scales each frame, where 1, 1 leaves it alone. */
        public Builder setScale(float scaleX, float scaleY) {
            mScaleX = scaleX;
            mScaleY = scaleY;
            return this;
        }

        /** Scales each frame to a height, keeping its aspect ratio. */
        public Builder setOutputHeight(int outputHeight) {
            mOutputHeight = outputHeight;
            return this;
        }

        /**
         * Rotates each frame clockwise, counted the way the camera and Exif count rotation, so
         * the value that came off {@code CameraView} can be passed straight in.
         */
        public Builder setRotationDegrees(int rotationDegrees) {
            mRotationDegrees = TransformMath.within360(rotationDegrees);
            return this;
        }

        /** Drops the recorded audio, leaving a video with no audio track. */
        public Builder setAudioRemoved(boolean audioRemoved) {
            mAudioRemoved = audioRemoved;
            return this;
        }

        /**
         * Replaces the recorded audio with the audio from another file.
         *
         * <p>The replacement is looped to the length of the video, so a shorter file repeats and
         * a longer one is cut off; either way the output lasts as long as the video.</p>
         */
        public Builder setAudioSource(@Nullable File audioSource) {
            mAudioSource = audioSource;
            return this;
        }

        /**
         * Joins part of another recording after the ones before it, so the output plays one,
         * then the next. Every other edit applies to every clip: a crop, turn or scale to each
         * frame, and a speed to each clip's pace.
         *
         * @param startMs where the part kept starts, in milliseconds from its start
         * @param endMs where it ends, or {@link VideoEdits#UNSET_TIME_MS} to run to the end
         */
        public Builder addClip(@NonNull File file, @IntRange(from = 0) long startMs, long endMs) {
            mClips.add(new Clip(file, startMs, endMs));
            return this;
        }

        /**
         * Fades each clip into the next over a time rather than cutting, both its picture and
         * its sound, so the output is that much shorter at each join. 0, the default, cuts. A
         * fade longer than half of a clip is shortened to that.
         */
        public Builder setCrossfadeMs(@IntRange(from = 0) long crossfadeMs) {
            mCrossfadeMs = crossfadeMs;
            return this;
        }

        /**
         * Plays the output faster or slower than it was recorded, from {@link #MIN_SPEED} to
         * {@link #MAX_SPEED}: 2 plays it in half the time. Voices keep their pitch.
         */
        public Builder setSpeed(@FloatRange(from = MIN_SPEED, to = MAX_SPEED) float speed) {
            mSpeed = speed;
            return this;
        }

        /**
         * Mixes music under the recorded sound, at a volume from 0 to 1 of the music's own,
         * looped to the length of the video as {@link #setAudioSource} loops a replacement.
         * The recorded sound is kept at its own volume.
         */
        public Builder setBackgroundMusic(@Nullable File music,
                @FloatRange(from = 0, to = 1) float volume) {
            mBackgroundMusic = music;
            mBackgroundMusicVolume = volume;
            return this;
        }

        /**
         * Draws items over every frame, such as an {@link OverlayView}'s, each shown for its own
         * time range and moved by its {@link Keyframe}s, with times counted from the start of
         * the output. The items are placed on a canvas of a size, such as the size the
         * {@code OverlayView} was given, which is stretched over each frame of the output.
         */
        public Builder setOverlays(@NonNull List<Overlay> overlays, float canvasWidth,
                float canvasHeight) {
            mOverlays = new ArrayList<>(overlays);
            mOverlayCanvasWidth = canvasWidth;
            mOverlayCanvasHeight = canvasHeight;
            return this;
        }

        /**
         * Steadies each recording: the camera's shake is taken out and its intended movement
         * kept. Each frame is cropped by 5% on every side to leave room to move it, and scaled
         * back to its size.
         *
         * <p>A recording is steadied from the camera's motion recorded with it, as CameraView
         * records with every video, where that motion matches its frames. Otherwise, as for a
         * video from another camera app, the motion from each frame to the next is measured in
         * the picture and the shake taken out of that. Measured motion is less exact: a subject
         * moving across most of the frame is taken for the camera, and a sensor's rolling
         * shutter is left as it is. The whole clip is then decoded once before the export
         * starts, which makes the export take a few times as long.</p>
         */
        public Builder setStabilized(boolean stabilized) {
            mStabilized = stabilized;
            return this;
        }

        /**
         * Changes the recorded voice: a robot, an echo or a phone call, the voices
         * {@link CameraView#setVoice} records and streams with. The sound keeps its length, so it
         * stays in step with the picture.
         */
        public Builder setVoice(@CameraView.Voice int voice) {
            mVoice = voice;
            return this;
        }

        /**
         * Pitches the recorded sound higher or lower without changing its pace, from
         * {@link CameraView#MIN_PITCH} to {@link CameraView#MAX_PITCH}: 2 is an octave up, 0.5 an
         * octave down. It goes with a {@link #setVoice voice}, which is applied to the pitched
         * sound.
         */
        public Builder setPitch(
                @FloatRange(from = CameraView.MIN_PITCH, to = CameraView.MAX_PITCH) float pitch) {
            mPitch = pitch;
            return this;
        }

        /**
         * Writes the video in a codec, so a recording can be re-encoded into another after it was
         * made: one of {@link CameraView#getSupportedVideoCodecs()}, the codecs this device has an
         * encoder for. A codec it has none for is written in one it has, and
         * {@link VideoEditor.OnVideoEditedListener#onVideoEdited(File, CameraView.VideoCodec)}
         * says which. {@link CameraView.VideoCodec#AUTO}, the default, leaves the choice to the
         * editor, which keeps the recording's own codec where it can.
         */
        public Builder setVideoCodec(@NonNull CameraView.VideoCodec codec) {
            mVideoCodec = Objects.requireNonNull(codec, "The codec cannot be null");
            return this;
        }

        /**
         * Writes the video at a bit rate, in bits a second, such as 2_000_000 for a smaller file
         * to share, or {@link CameraView#VIDEO_BIT_RATE_AUTO}, the default, for the encoder's own
         * rate for the size. A rate re-encodes the video even where no other edit would, and one
         * outside what the encoder takes is held to its range. The sound keeps its own rate.
         */
        public Builder setVideoBitRate(@IntRange(from = 0) int bitsPerSecond) {
            mVideoBitRate = bitsPerSecond;
            return this;
        }

        /**
         * Runs the exported sound through a processor of your own, such as the one
         * {@link CameraView#setAudioProcessor} records with: once the clips are joined, each with
         * its {@link #setVoice voice} and {@link #setPitch pitch}, and any music is mixed in. It
         * is started before the export's first sample and stopped after its last, on a
         * background thread; see {@link AudioProcessor}. Null, the default, leaves the sound as it
         * is.
         */
        public Builder setAudioProcessor(@Nullable AudioProcessor processor) {
            mAudioProcessor = processor;
            return this;
        }

        public VideoEdits build() {
            if (mAudioRemoved && mAudioSource != null) {
                throw new IllegalStateException("Cannot both remove the audio track and replace it");
            }
            if (mBackgroundMusic != null && (mAudioRemoved || mAudioSource != null)) {
                throw new IllegalStateException(
                        "Music goes under the recorded sound, which is removed or replaced");
            }
            if ((mVoice != CameraView.VOICE_NONE || mPitch != 1f)
                    && (mAudioRemoved || mAudioSource != null)) {
                throw new IllegalStateException(
                        "A voice changes the recorded sound, which is removed or replaced");
            }
            if (mAudioProcessor != null && mAudioRemoved) {
                throw new IllegalStateException(
                        "An audio processor changes the sound, which is removed");
            }
            if (mVoice < CameraView.VOICE_NONE || mVoice > CameraView.VOICE_PHONE) {
                throw new IllegalArgumentException("No such voice: " + mVoice);
            }
            if (!(mPitch >= CameraView.MIN_PITCH && mPitch <= CameraView.MAX_PITCH)) {
                throw new IllegalArgumentException("Pitch must be " + CameraView.MIN_PITCH
                        + " to " + CameraView.MAX_PITCH + ": " + mPitch);
            }
            if (mVideoBitRate < 0) {
                throw new IllegalArgumentException(
                        "Video bit rate cannot be negative: " + mVideoBitRate);
            }
            checkTimeRange(mStartMs, mEndMs);
            for (Clip clip : mClips) {
                checkTimeRange(clip.mStartMs, clip.mEndMs);
            }
            if (mCrop != null && !isWithinFrame(mCrop)) {
                throw new IllegalArgumentException("Crop must be a non-empty fraction of the frame: " + mCrop);
            }
            if (!isPositive(mScaleX) || !isPositive(mScaleY)) {
                throw new IllegalArgumentException("Scale must be positive: " + mScaleX + ", " + mScaleY);
            }
            if (mOutputHeight != UNSET_HEIGHT && mOutputHeight <= 0) {
                throw new IllegalArgumentException("Output height must be positive: " + mOutputHeight);
            }
            if (mCrossfadeMs < 0) {
                throw new IllegalArgumentException("A crossfade cannot be negative: " + mCrossfadeMs);
            }
            if (!(mSpeed >= MIN_SPEED && mSpeed <= MAX_SPEED)) {
                throw new IllegalArgumentException("Speed must be " + MIN_SPEED + " to " + MAX_SPEED
                        + ": " + mSpeed);
            }
            if (!(mBackgroundMusicVolume >= 0f && mBackgroundMusicVolume <= 1f)) {
                throw new IllegalArgumentException("Volume must be 0 to 1: " + mBackgroundMusicVolume);
            }
            if (!mOverlays.isEmpty()
                    && (!isPositive(mOverlayCanvasWidth) || !isPositive(mOverlayCanvasHeight))) {
                throw new IllegalArgumentException("Items need a canvas: " + mOverlayCanvasWidth
                        + "x" + mOverlayCanvasHeight);
            }

            return new VideoEdits(this);
        }

        private static void checkTimeRange(long startMs, long endMs) {
            if (startMs < 0) {
                throw new IllegalArgumentException("Clip cannot start before the recording does: " + startMs);
            }
            if (endMs != UNSET_TIME_MS && endMs <= startMs) {
                throw new IllegalArgumentException("Clip must end after it starts: " + startMs + " to " + endMs);
            }
        }

        private static boolean isWithinFrame(@NonNull RectF crop) {
            return crop.left >= 0f && crop.top >= 0f && crop.right <= 1f && crop.bottom <= 1f
                    && crop.left < crop.right && crop.top < crop.bottom;
        }

        private static boolean isPositive(float scale) {
            return scale > 0f && !Float.isInfinite(scale);
        }
    }
}
