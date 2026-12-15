package com.xlythe.camera.compose

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Rect
import kotlin.time.Duration

/**
 * The changes to make to a recorded video, which [VideoExporter] writes as a new video, leaving
 * the original alone.
 *
 * They apply to the video as it's meant to be seen, already turned upright as its file says, in
 * this order: the trim to [start] and [end], the [speed], the quarter turn, the [crop], then the
 * [height]. The crop is a part of the turned video, as an editing screen shows it. [clips] play
 * after the video, each trimmed as it says and changed as the video is, so the whole edit has one
 * size and pace.
 */
@Immutable
public class VideoEdits(
    /** Where the edited video starts, measured from the start of the recording. */
    public val start: Duration = Duration.ZERO,
    /** Where it ends, measured from the start of the recording, or null for the recording's end. */
    public val end: Duration? = null,
    /**
     * How much faster than recorded it plays, from [MIN_SPEED] to [MAX_SPEED], where 1 is the
     * recorded pace. The sound keeps its pitch.
     */
    public val speed: Float = 1f,
    /** How far the video is turned clockwise: 0, 90, 180 or 270 degrees. */
    public val rotationDegrees: Int = 0,
    /**
     * The part to keep, as fractions of the turned video, with (0, 0) at its top left and (1, 1)
     * at its bottom right; or null to keep all of it.
     */
    public val crop: Rect? = null,
    /**
     * How tall the edited video is, in pixels, its width keeping the proportions; or null for the
     * height the turn and crop leave. Sizes are rounded to even numbers of pixels, which video
     * encoders need. Where the encoder can't write a size, the video comes out at the nearest
     * larger size it can, in the same proportions: some phones' encoders write nothing under 128
     * pixels tall.
     */
    public val height: Int? = null,
    /**
     * Recordings that play after this one, in order. One of another shape is fitted inside the
     * first one's frame.
     */
    public val clips: List<VideoClip> = emptyList(),
    /**
     * How long each recording fades into the next, its picture and sound both; zero cuts from one
     * to the next. A fade shortens the whole by its length at every join, and one longer than
     * half the shortest recording's part is shortened to that.
     */
    public val crossfade: Duration = Duration.ZERO,
    /** What's heard. */
    public val sound: VideoSound = VideoSound(),
) {
    init {
        require(!start.isNegative()) { "A video starts at 0 or later, not $start" }
        require(end == null || end > start) { "A video ends after it starts: $start to $end" }
        require(speed in MIN_SPEED..MAX_SPEED) { "Speed is $MIN_SPEED to $MAX_SPEED, not $speed" }
        require(rotationDegrees == 0 || rotationDegrees == 90 || rotationDegrees == 180 || rotationDegrees == 270) {
            "A quarter turn is 0, 90, 180 or 270 degrees, not $rotationDegrees"
        }
        if (crop != null) {
            require(crop.left >= 0f && crop.top >= 0f && crop.right <= 1f && crop.bottom <= 1f) {
                "A crop is fractions of the video, from 0 to 1: $crop"
            }
            require(crop.left < crop.right && crop.top < crop.bottom) { "A crop keeps something: $crop" }
        }
        require(height == null || height >= MIN_HEIGHT) { "A video is at least $MIN_HEIGHT pixels tall, not $height" }
        require(!crossfade.isNegative()) { "A crossfade lasts 0 or longer, not $crossfade" }
    }

    /** These edits with some of them changed. */
    public fun copy(
        start: Duration = this.start,
        end: Duration? = this.end,
        speed: Float = this.speed,
        rotationDegrees: Int = this.rotationDegrees,
        crop: Rect? = this.crop,
        height: Int? = this.height,
        clips: List<VideoClip> = this.clips,
        crossfade: Duration = this.crossfade,
        sound: VideoSound = this.sound,
    ): VideoEdits = VideoEdits(start, end, speed, rotationDegrees, crop, height, clips, crossfade, sound)

    override fun equals(other: Any?): Boolean =
        other is VideoEdits && start == other.start && end == other.end && speed == other.speed &&
            rotationDegrees == other.rotationDegrees && crop == other.crop && height == other.height &&
            clips == other.clips && crossfade == other.crossfade && sound == other.sound

    override fun hashCode(): Int {
        var result = start.hashCode()
        result = 31 * result + end.hashCode()
        result = 31 * result + speed.hashCode()
        result = 31 * result + rotationDegrees
        result = 31 * result + crop.hashCode()
        result = 31 * result + (height ?: 0)
        result = 31 * result + clips.hashCode()
        result = 31 * result + crossfade.hashCode()
        result = 31 * result + sound.hashCode()
        return result
    }

    override fun toString(): String =
        "VideoEdits(start=$start, end=$end, speed=$speed, rotationDegrees=$rotationDegrees, crop=$crop, " +
            "height=$height, clips=$clips, crossfade=$crossfade, sound=$sound)"

    public companion object {
        /** The slowest speed: a quarter of the recorded pace. */
        public const val MIN_SPEED: Float = 0.25f

        /** The fastest speed: four times the recorded pace. */
        public const val MAX_SPEED: Float = 4f

        /** The smallest [height] an edit may ask for, in pixels. */
        public const val MIN_HEIGHT: Int = 64
    }
}

/** A recording that plays after the edited one, from [start] to [end] of it. */
@Immutable
public class VideoClip(
    /** The recording. */
    public val media: Media,
    /** Where the clip starts, measured from the start of the recording. */
    public val start: Duration = Duration.ZERO,
    /** Where it ends, measured from the start of the recording, or null for the recording's end. */
    public val end: Duration? = null,
) {
    init {
        require(!start.isNegative()) { "A clip starts at 0 or later, not $start" }
        require(end == null || end > start) { "A clip ends after it starts: $start to $end" }
    }

    override fun equals(other: Any?): Boolean =
        other is VideoClip && media == other.media && start == other.start && end == other.end

    override fun hashCode(): Int = 31 * (31 * media.hashCode() + start.hashCode()) + end.hashCode()

    override fun toString(): String = "VideoClip(media=$media, start=$start, end=$end)"
}

/**
 * What an edited video sounds like: the recorded sound, unless it's [removed] or a [replacement]
 * plays instead, with [music] under it.
 */
@Immutable
public class VideoSound(
    /**
     * Whether the recorded sound is left out. With no [replacement] or [music], the edited video
     * has no sound at all.
     */
    public val removed: Boolean = false,
    /**
     * Sound that plays instead of the recorded sound, from the start, repeated to the end of the
     * video; or null to keep the recorded sound.
     */
    public val replacement: Media? = null,
    /** Music that plays under the sound, from the start, repeated to the end; or null for none. */
    public val music: Media? = null,
    /** How loud the [music] is, from 0 for silent to 1 for as loud as it was recorded. */
    public val musicVolume: Float = 1f,
) {
    init {
        require(musicVolume in 0f..1f) { "Music's volume is 0 to 1, not $musicVolume" }
    }

    /** Whether the edited video keeps the recorded sound. */
    internal val keepsRecorded: Boolean get() = !removed && replacement == null

    override fun equals(other: Any?): Boolean =
        other is VideoSound && removed == other.removed && replacement == other.replacement &&
            music == other.music && musicVolume == other.musicVolume

    override fun hashCode(): Int {
        var result = removed.hashCode()
        result = 31 * result + replacement.hashCode()
        result = 31 * result + music.hashCode()
        result = 31 * result + musicVolume.hashCode()
        return result
    }

    override fun toString(): String =
        "VideoSound(removed=$removed, replacement=$replacement, music=$music, musicVolume=$musicVolume)"
}

/** A video codec an edited video is written in. */
public enum class VideoCodec {
    /** H.264, which every player plays. */
    H264,

    /** HEVC, about half H.264's size for the same picture, which newer players play. */
    HEVC,
}
