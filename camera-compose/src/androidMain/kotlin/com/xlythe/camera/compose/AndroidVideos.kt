package com.xlythe.camera.compose

import android.content.Context
import android.graphics.RectF
import android.media.MediaCodecList
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.edit.VideoEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import com.xlythe.view.camera.edit.VideoEdits as EditorEdits

/**
 * Videos edited with camera-view's [VideoEditor], which runs media3's Transformer: the same
 * export camera-view's own callers get, so a video edited here and one edited there match.
 */
internal class AndroidVideos(
    /** The application, which the editor reads the clips with. */
    private val context: Context,
    override val io: MediaIo,
) : VideoPlatform {
    override suspend fun codecs(): Set<VideoCodec> = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return@withContext emptySet()
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
        fun encodes(mimeType: String) = encoders.any { info -> info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } }
        buildSet {
            if (encodes(AVC)) add(VideoCodec.H264)
            if (encodes(HEVC)) add(VideoCodec.HEVC)
        }
    }

    override suspend fun export(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation {
        // camera-view's editor runs media3's Transformer, which needs Android 6.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) throw MediaException(MediaFailure.NotImplemented)
        return edit(job, path, progress)
    }

    /** [export], once the editor runs here. */
    @RequiresApi(Build.VERSION_CODES.M)
    private suspend fun edit(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation {
        val readable = withContext(Dispatchers.IO) { job.recordings.all { Mp4Info.read(it.path)?.video != null } }
        if (!readable) throw MediaException(MediaFailure.NotImplemented)
        val edits = editorEdits(job)
        val output = File(path)
        withContext(Dispatchers.Main) {
            coroutineScope {
                val editor = VideoEditor(context, File(job.recordings.first().path), output, edits)
                // Null once the video is written, else why it wasn't.
                val done = CompletableDeferred<Exception?>()
                editor.onVideoEditedListener = object : VideoEditor.OnVideoEditedListener {
                    override fun onVideoEdited(file: File) {
                        done.complete(null)
                    }

                    override fun onFailure(exception: Exception) {
                        done.complete(exception)
                    }

                    override fun onFailure() {
                        done.complete(IOException("The edit failed"))
                    }
                }
                editor.start()
                val reporter = launch {
                    while (isActive) {
                        val percent = editor.progress
                        if (percent != VideoEditor.PROGRESS_UNKNOWN) progress(percent / 100f)
                        delay(PROGRESS_MILLIS)
                    }
                }
                try {
                    done.await()?.let { throw MediaException(failureOf(it, output), it) }
                } catch (e: CancellationException) {
                    // Transformer stops on the main thread before this returns, so it writes no more.
                    editor.cancel()
                    throw e
                } finally {
                    reporter.cancel()
                }
            }
        }
        return when (withContext(Dispatchers.IO) { Mp4Info.read(path)?.video?.rotationDegrees }) {
            90 -> MediaOrientation.ROTATE_90
            180 -> MediaOrientation.ROTATE_180
            270 -> MediaOrientation.ROTATE_270
            else -> MediaOrientation.NORMAL
        }
    }

    /** [job] as the editor's edits. */
    private fun editorEdits(job: VideoJob): EditorEdits {
        val edits = job.edits
        val first = job.recordings.first()
        val builder = EditorEdits.Builder()
            .setTimeRangeMs(first.start.inWholeMilliseconds, first.end?.inWholeMilliseconds ?: EditorEdits.UNSET_TIME_MS)
            .setRotationDegrees(edits.rotationDegrees)
            .setSpeed(edits.speed)
            .setVideoCodec(if (job.codec == VideoCodec.HEVC) CameraView.VideoCodec.HEVC else CameraView.VideoCodec.H264)
            .setAudioRemoved(edits.sound.removed)
        edits.crop?.let { builder.setCrop(unturned(it, edits.rotationDegrees)) }
        edits.height?.let { builder.setOutputHeight(it) }
        for (clip in job.recordings.drop(1)) {
            builder.addClip(File(clip.path), clip.start.inWholeMilliseconds, clip.end?.inWholeMilliseconds ?: EditorEdits.UNSET_TIME_MS)
        }
        builder.setCrossfadeMs(edits.crossfade.inWholeMilliseconds)
        job.replacement?.let { builder.setAudioSource(File(it)) }
        job.music?.let { builder.setBackgroundMusic(File(it), edits.sound.musicVolume) }
        return builder.build()
    }

    /**
     * [crop] of the turned video as the editor takes it: of the recording as it's shown, before
     * the edit's turn of [degrees] clockwise.
     */
    private fun unturned(crop: Rect, degrees: Int): RectF = when (degrees) {
        90 -> RectF(crop.top, 1 - crop.right, crop.bottom, 1 - crop.left)
        180 -> RectF(1 - crop.right, 1 - crop.bottom, 1 - crop.left, 1 - crop.top)
        270 -> RectF(1 - crop.bottom, crop.left, 1 - crop.top, crop.right)
        else -> RectF(crop.left, crop.top, crop.right, crop.bottom)
    }

    /**
     * What [exception], from an export to [output], comes to: a full disk where the write ran
     * out of room or the disk is all but full now, and otherwise an encoder's or a file's error.
     */
    private fun failureOf(exception: Exception, output: File): MediaFailure {
        val causes = generateSequence<Throwable>(exception) { it.cause }.take(MAX_CAUSES).toList()
        if (causes.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }) return MediaFailure.StorageFull
        if (causes.any { it is FileNotFoundException }) return MediaFailure.NotFound
        val folder = output.absoluteFile.parentFile ?: return MediaFailure.IoError
        return if (folder.usableSpace < LOW_SPACE_BYTES) MediaFailure.StorageFull else MediaFailure.IoError
    }

    private companion object {
        /** H.264's MIME type. */
        const val AVC = "video/avc"

        /** HEVC's MIME type. */
        const val HEVC = "video/hevc"

        /** How often progress is read. */
        const val PROGRESS_MILLIS = 100L

        /** How deep into an exception's causes a full disk is looked for. */
        const val MAX_CAUSES = 16

        /** Free space below which a failed export is taken to have run out of room. */
        const val LOW_SPACE_BYTES = 1L * 1024 * 1024
    }
}

@Composable
internal actual fun rememberPlatformVideos(): VideoPlatform {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidVideos(context, MediaIo(library = MediaStoreLibrary(context))) }
}
