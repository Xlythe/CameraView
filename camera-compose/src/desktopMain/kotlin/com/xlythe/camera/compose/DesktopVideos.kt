package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.media.DesktopLibrary
import com.xlythe.camera.compose.media.DesktopPlatform
import com.xlythe.camera.compose.media.EncoderCatalog
import com.xlythe.camera.compose.media.EncoderSupport
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.MediaRuntimeException
import com.xlythe.camera.compose.media.TranscodePlan
import com.xlythe.camera.compose.media.VideoTranscoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import com.xlythe.camera.compose.media.VideoCodec as DesktopCodec

/**
 * Edits videos with the machine's GStreamer: its decoders, its scaletempo to keep the sound's
 * pitch at another speed, and the encoders the desktop recorder uses, the OS's own first.
 */
internal class DesktopVideos(
    override val io: MediaIo = MediaIo(),
    /** The runtime, loaded on first use; replaced in tests. */
    private val runtime: () -> MediaRuntime = MediaRuntime::get,
    /** The encoders the runtime has; replaced in tests to take encoders away. */
    private val catalogOf: (MediaRuntime) -> EncoderCatalog = ::EncoderCatalog,
) : VideoPlatform {
    override suspend fun codecs(): Set<VideoCodec> = withContext(Dispatchers.IO) {
        val catalog = try {
            catalogOf(runtime())
        } catch (e: MediaRuntimeException) {
            return@withContext emptySet()
        }
        VideoCodec.entries.filterTo(mutableSetOf()) { catalog.video(it.desktop) is EncoderSupport.Supported }
    }

    override suspend fun export(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation =
        withContext(Dispatchers.IO) {
            val media = try {
                runtime()
            } catch (e: MediaRuntimeException) {
                throw MediaException(MediaFailure.NotImplemented, e)
            }
            val catalog = catalogOf(media)
            val infos = job.recordings.map { Mp4Info.read(it.path) }
            val plan = TranscodePlan.of(job, infos)
            val encoder = catalog.videoChoices(job.codec.desktop).firstOrNull { it.codec == job.codec.desktop }
                ?: throw MediaException(MediaFailure.NotImplemented)
            val audioEncoder = if (plan.hasSound) {
                if (catalog.audio() !is EncoderSupport.Supported) throw MediaException(MediaFailure.NotImplemented)
                MediaRuntime.aacEncoders(media.platform.os).first(media::hasElement)
            } else {
                null
            }
            try {
                VideoTranscoder(media, plan, encoder, audioEncoder).run(path, progress)
            } catch (e: IllegalArgumentException) {
                // A pipeline GStreamer can't build lacks an element: something this machine can't do.
                throw MediaException(MediaFailure.NotImplemented, e)
            }
            MediaOrientation.NORMAL
        }

    /** The desktop's own name for a codec. */
    private val VideoCodec.desktop: DesktopCodec
        get() = when (this) {
            VideoCodec.H264 -> DesktopCodec.H264
            VideoCodec.HEVC -> DesktopCodec.HEVC
        }
}

@Composable
internal actual fun rememberPlatformVideos(): VideoPlatform = remember {
    DesktopVideos(MediaIo(library = DesktopPlatform.current()?.let { DesktopLibrary.create(it.os) }))
}
