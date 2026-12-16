package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * Writes edited videos: a recording, with [VideoEdits], as a new MP4, leaving the original alone.
 *
 * What comes through:
 * - **Sync.** Picture and sound stay together through every trim, speed and join, to within a
 *   frame.
 * - **Size.** The video's own size, turned and cropped as asked, unless the edits give a height.
 * - **Progress.** How far an export has got, as it goes.
 * - **Cancellation.** Cancelling the call writes nothing, as any failure does.
 */
public class VideoExporter internal constructor(
    /** What reads, edits and writes videos on this platform. */
    private val platform: VideoPlatform,
) {
    /**
     * The codecs this platform writes edited videos in: H.264 where the system has an encoder
     * for it, which is everywhere but a desktop whose media runtime lacks one, and HEVC where it
     * has one for that. Android before 6 edits no videos, so it has none.
     */
    public suspend fun codecs(): Set<VideoCodec> = platform.codecs()

    /**
     * Writes [media], a video, edited as [edits] say, to [destination] as an MP4, and returns the
     * new video.
     *
     * @param codec the codec to write, one of [codecs]; null for H.264 where the platform writes
     *     it, and otherwise the one it does
     * @param onProgress how far the export has got, from 0 to 1, called in the calling coroutine's
     *     context; it never goes back, and it's 1 once the video is written
     * @throws MediaException with [MediaFailure.NotFound] where the video, a clip or a sound can't
     *     be found, [MediaFailure.NotImplemented] for a codec this platform doesn't write or a video
     *     it can't read, [MediaFailure.StorageFull] where the video doesn't fit, and
     *     [MediaFailure.IoError] where the encoder fails
     */
    public suspend fun export(
        media: Media,
        edits: VideoEdits,
        destination: MediaDestination,
        codec: VideoCodec? = null,
        onProgress: (Float) -> Unit = {},
    ): Media {
        val codecs = platform.codecs()
        val written = when {
            codec != null -> codec.also { if (it !in codecs) throw MediaException(MediaFailure.NotImplemented) }
            VideoCodec.H264 in codecs -> VideoCodec.H264
            else -> codecs.firstOrNull() ?: throw MediaException(MediaFailure.NotImplemented)
        }
        val opened = mutableListOf<Media>()
        try {
            suspend fun open(source: Media, mimeType: MimeType = source.mimeType): String {
                val file = platform.io.asFile(source.source ?: throw MediaException(MediaFailure.NotFound), mimeType, source.orientation)
                opened += file
                val path = (file.source as MediaSource.File).path
                if (platform.io.sizeOf(path) == null) throw MediaException(MediaFailure.NotFound)
                return path
            }
            val recordings = listOf(VideoPart(open(media), edits.start, edits.end)) +
                edits.clips.map { VideoPart(open(it.media), it.start, it.end) }
            val job = VideoJob(
                recordings = recordings,
                edits = edits,
                replacement = edits.sound.replacement?.let { open(it) },
                music = edits.sound.music?.let { open(it) },
                codec = written,
            )
            return exportReporting(job, destination, onProgress)
        } finally {
            opened.forEach { it.close() }
        }
    }

    /** Runs [job] into [destination], handing [onProgress] what the platform reports, in order. */
    private suspend fun exportReporting(job: VideoJob, destination: MediaDestination, onProgress: (Float) -> Unit): Media {
        val progress = MutableStateFlow(0f)
        var reported = -1f
        fun report(fraction: Float) {
            if (fraction > reported) {
                reported = fraction
                onProgress(fraction)
            }
        }
        val media = coroutineScope {
            val reporter = launch { progress.collect { report(it) } }
            try {
                platform.io.writeFile(destination, MimeType.MP4) { path ->
                    platform.export(job, path) { fraction ->
                        val clamped = fraction.coerceIn(0f, PROGRESS_BEFORE_WRITTEN)
                        // A platform may report from several threads; only a step forward counts.
                        while (true) {
                            val last = progress.value
                            if (clamped <= last || progress.compareAndSet(last, clamped)) break
                        }
                    }
                }
            } finally {
                reporter.cancel()
            }
        }
        report(1f)
        return media
    }

    private companion object {
        /** The furthest a platform's own progress goes: 1 waits until the file is in place. */
        const val PROGRESS_BEFORE_WRITTEN = 0.999f
    }
}

/** The platform's video exporter, for this composition. */
@Composable
public fun rememberVideoExporter(): VideoExporter {
    val platform = rememberVideoPlatform()
    return remember(platform) { VideoExporter(platform) }
}

/** A recording in an export, and the part of it that plays. */
internal class VideoPart(
    /** The recording's file. */
    val path: String,
    /** Where the part starts in it. */
    val start: Duration,
    /** Where it ends, or null for the recording's end. */
    val end: Duration?,
)

/** An export, with every file it reads on disk. */
internal class VideoJob(
    /** The edited recording, then its clips, in the order they play. */
    val recordings: List<VideoPart>,
    /** The edits, which apply to every recording alike. */
    val edits: VideoEdits,
    /** The file of the sound that replaces the recorded sound, or null. */
    val replacement: String?,
    /** The file of the music under the sound, or null. */
    val music: String?,
    /** The codec to write. */
    val codec: VideoCodec,
)

/** What reads, edits and writes videos on a platform. */
internal interface VideoPlatform {
    /** The platform's reads and writes. */
    val io: MediaIo

    /** The codecs it writes. */
    suspend fun codecs(): Set<VideoCodec>

    /**
     * Writes [job] to [path] as an MP4, handing [progress] how far it's got, from 0 to 1, on any
     * thread, and returns how the written video turns upright. Cancelling it stops the encoder;
     * whatever it left at [path] is deleted by the caller.
     */
    suspend fun export(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation
}

/** A platform to use instead of the platform's own, for tests. */
internal val LocalVideoPlatform: ProvidableCompositionLocal<VideoPlatform?> = staticCompositionLocalOf { null }

/** This composition's video platform. */
@Composable
internal fun rememberVideoPlatform(): VideoPlatform = LocalVideoPlatform.current ?: rememberPlatformVideos()

/** The platform's own video platform. */
@Composable
internal expect fun rememberPlatformVideos(): VideoPlatform
