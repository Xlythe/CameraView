package com.xlythe.camera.compose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.VideoView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Android's media, reading MediaStore for a [MediaSource.Library] item. */
@Composable
internal actual fun rememberPlatformMedia(): MediaPlatform {
    val context = LocalContext.current
    return remember(context) { AndroidMedia(context) }
}

/**
 * Android's media: pictures decoded by BitmapFactory, frames by MediaMetadataRetriever, and video
 * played by camera-view's [VideoView].
 */
internal class AndroidMedia(
    /** The screen's context, which the player's view belongs to. */
    private val context: Context,
    /** Reads media as a file. */
    override val io: MediaIo = MediaIo(library = MediaStoreLibrary(context)),
) : MediaPlatform {
    override suspend fun picture(path: String, mimeType: MimeType, size: IntSize): ImageBitmap =
        withContext(Dispatchers.IO) {
            if (!File(path).isFile) throw MediaException(MediaFailure.NotFound)
            if (mimeType == MimeType.HEIC && Build.VERSION.SDK_INT < 28 || mimeType == MimeType.DNG) {
                // BitmapFactory reads HEIF from Android 9, and never reads DNG.
                throw MediaException(MediaFailure.NotImplemented)
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw MediaException(MediaFailure.IoError)
            // BitmapFactory leaves the pixels as stored, turning nothing as Exif says.
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, size)
            }
            val bitmap = BitmapFactory.decodeFile(path, options) ?: throw MediaException(MediaFailure.IoError)
            bitmap.asImageBitmap()
        }

    override suspend fun videoFrame(path: String, position: Duration, size: IntSize): ImageBitmap =
        withContext(Dispatchers.IO) {
            if (!File(path).isFile) throw MediaException(MediaFailure.NotFound)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(path)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                // The last frame starts before the end, and a time past it finds no frame.
                val asked = position.inWholeMicroseconds.coerceAtLeast(0)
                val timeUs = durationMs?.let { minOf(asked, maxOf(0, it * 1000 - LAST_FRAME_MARGIN_US)) } ?: asked
                // The frame is turned upright as the video says.
                // The retriever takes the frame nearest the time; the one showing then is asked
                // for by its own time, as the other platforms give it.
                val showing = runCatching { FrameTimes(path).use { it.showingAt(timeUs) } }.getOrNull() ?: timeUs
                val frame = scaledFrame(retriever, showing, size) ?: throw MediaException(MediaFailure.IoError)
                frame.asImageBitmap()
            } catch (e: MediaException) {
                throw e
            } catch (e: RuntimeException) {
                // A file the retriever can't read.
                throw MediaException(MediaFailure.IoError, e)
            } finally {
                retriever.release()
            }
        }

    override fun openVideo(path: String, events: (VideoEvent) -> Unit): VideoPlayer =
        AndroidVideoPlayer(context, File(path), events)

    /** The frame at [timeUs], no smaller than covers [size] where it's larger. */
    private fun scaledFrame(retriever: MediaMetadataRetriever, timeUs: Long, size: IntSize): Bitmap? {
        val option = MediaMetadataRetriever.OPTION_CLOSEST
        val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
        val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull()
        if (width == null || height == null || width <= 0 || height <= 0 ||
            size.width <= 0 || size.height <= 0
        ) {
            return retriever.getFrameAtTime(timeUs, option)
        }
        val quarterTurn = rotation == 90 || rotation == 270
        val uprightWidth = if (quarterTurn) height else width
        val uprightHeight = if (quarterTurn) width else height
        val scale = max(size.width / uprightWidth.toFloat(), size.height / uprightHeight.toFloat())
        if (scale >= 1f) return retriever.getFrameAtTime(timeUs, option)
        // The long side of the smallest frame that covers the size. A square of that side fits
        // the frame to it whichever way round the retriever measures it.
        val side = max(1, ceil(max(uprightWidth, uprightHeight) * scale).toInt())
        if (Build.VERSION.SDK_INT >= 27) return retriever.getScaledFrameAtTime(timeUs, option, side, side)
        val frame = retriever.getFrameAtTime(timeUs, option) ?: return null
        val fit = side / max(frame.width, frame.height).toFloat()
        val scaled = Bitmap.createScaledBitmap(
            frame, max(1, ceil(frame.width * fit).toInt()), max(1, ceil(frame.height * fit).toInt()), true)
        if (scaled !== frame) frame.recycle()
        return scaled
    }

    private companion object {
        /** How far before the end a time past it is moved, to find the last frame. */
        const val LAST_FRAME_MARGIN_US = 1_000L
    }
}

/**
 * The largest power of two to sample a [width] by [height] picture down by that still covers
 * [size], as BitmapFactory samples by no other steps.
 */
internal fun sampleSize(width: Int, height: Int, size: IntSize): Int {
    if (size.width <= 0 || size.height <= 0) return 1
    var sample = 1
    while (width / (sample * 2) >= size.width && height / (sample * 2) >= size.height) sample *= 2
    return sample
}

/**
 * A video file played by camera-view's [VideoView], which turns it upright, follows the window's
 * HDR mode for an HDR file, and lets headsets control it once it plays.
 */
internal class AndroidVideoPlayer(
    context: Context,
    /** The file. */
    private val file: File,
    /** Hears what the video says of itself. */
    private val events: (VideoEvent) -> Unit,
) : VideoPlayer {
    /** Reads the file's frame times as it opens, and applies the seeks that come before then. */
    private val seeker = Executors.newSingleThreadExecutor()

    /** Every frame's time, in microseconds and in order, once read; null before then or if unreadable. */
    @Volatile
    private var frameTimes: LongArray? = null

    /** Whether [frameTimes] has been read, or found unreadable. */
    @Volatile
    private var frameTimesRead = false

    /** Counts seeks, so that only the latest is applied. Written on the main thread. */
    @Volatile
    private var seeks = 0

    /** Where results from [seeker] are applied. */
    private val main = Handler(Looper.getMainLooper())

    /** The view that plays it. */
    internal val view = VideoView(context)

    /** Whether [close] has run, after which it says nothing more. */
    private var closed = false

    init {
        seeker.execute {
            frameTimes = runCatching { FrameTimes(file.path).use { it.all() } }.getOrNull()
            frameTimesRead = true
        }
        view.setPrepareListener(object : VideoView.PrepareListener {
            override fun onPrepared() {
                if (closed) return
                events(VideoEvent.Ready(
                    view.durationMillis.milliseconds, IntSize(view.videoWidth, view.videoHeight)))
            }

            override fun onPrepareFailed() {
                if (!closed) events(VideoEvent.Failed(MediaFailure.IoError))
            }
        })
        view.setEventListener(object : VideoView.EventListener {
            override fun onPlay() {
                if (!closed) events(VideoEvent.Playing(true))
            }

            override fun onPause() {
                if (!closed) events(VideoEvent.Playing(false))
            }
        })
        view.setOnCompletionListener {
            if (!closed && !view.isLooping) events(VideoEvent.Ended)
        }
        if (file.isFile) {
            view.setFile(file)
        } else {
            // Said once the caller has the player, as a failure to prepare would be.
            Handler(Looper.getMainLooper()).post {
                if (!closed) events(VideoEvent.Failed(MediaFailure.NotFound))
            }
        }
    }

    override fun play() {
        view.play()
    }

    override fun pause() {
        view.pause()
    }

    /**
     * Shows the frame showing at [position]. Android's player seeks to the first frame at or after
     * the time it's given, so it's given the time of the frame showing then, which the file's
     * sample times say.
     */
    override fun seekTo(position: Duration) {
        if (closed) return
        val seek = ++seeks
        val asked = position.inWholeMicroseconds.coerceAtLeast(0)
        // At once, where the times are known: a seek that reaches the player a moment after it
        // starts can leave its sound, and so its clock, stalled.
        if (frameTimesRead) return seekToFrameAt(asked)
        seeker.execute {
            main.post { if (!closed && seek == seeks) seekToFrameAt(asked) }
        }
    }

    /** Seeks to the frame showing at [timeUs], once the frame times are read. */
    private fun seekToFrameAt(timeUs: Long) {
        val showing = frameTimes?.showingAt(timeUs) ?: timeUs
        // Milliseconds rounded down, so the frame starting then is the first after.
        view.seekTo(showing / 1000, TimeUnit.MILLISECONDS)
    }

    /** Where it is, as the view says. */
    override val position: Duration
        get() = view.positionMillis.milliseconds

    /** Whether it plays again from the start at its end, which the view holds. */
    override var looping: Boolean
        get() = view.isLooping
        set(value) = view.setShouldLoop(value)

    /** How loud it plays, which the view takes at once. */
    override var volume: Float = 1f
        set(value) {
            field = value
            view.setVolume(value)
        }

    @Composable
    override fun Content(placement: IntRect?, modifier: Modifier) {
        Box(modifier) {
            // Shown from the start, as the view prepares the file only once it has a surface;
            // until the video's size is known it fills the viewer, showing nothing.
            AndroidView(
                factory = { view },
                modifier = Modifier.matchParentSize().layout { measurable, constraints ->
                    val place = placement
                        ?: IntRect(0, 0, constraints.maxWidth, constraints.maxHeight)
                    val placeable = measurable.measure(Constraints.fixed(place.width, place.height))
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        placeable.place(place.left, place.top)
                    }
                },
            )
            // Over the view, so that taps reach the app rather than the view, which plays or
            // pauses on a tap where no other platform's player does.
            Box(Modifier.matchParentSize().pointerInput(Unit) {})
        }
    }

    override fun close() {
        closed = true
        seeker.shutdown()
        view.setPrepareListener(null)
        view.setEventListener(null)
        view.setOnCompletionListener(null)
        view.pause()
        view.setFile(null)
    }
}

/**
 * A video file's frame times, read from its samples: which frame shows at a time, as the other
 * platforms' players and frame grabbers take it, where Android's take the nearest or the next.
 */
internal class FrameTimes(path: String) : AutoCloseable {
    /** Reads the samples. */
    private val extractor = MediaExtractor().apply { setDataSource(path) }

    /** Whether the file has a video track, now selected. */
    private val hasVideo: Boolean = (0 until extractor.trackCount).firstOrNull {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
    }?.also { extractor.selectTrack(it) } != null

    /**
     * The time, in microseconds, of the frame showing at [timeUs]: the latest that starts at or
     * before it. Null where the file has no video or no frame starts by then.
     */
    fun showingAt(timeUs: Long): Long? {
        if (!hasVideo) return null
        extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var showing: Long? = null
        // Samples come in decoding order, where a frame can follow one that shows after it, so
        // the search goes on a few frames past the time.
        var past = 0
        while (past < REORDER_DEPTH) {
            val sampleUs = extractor.sampleTime
            if (sampleUs < 0) break
            if (sampleUs <= timeUs) {
                if (showing == null || sampleUs > showing) showing = sampleUs
            } else {
                past++
            }
            if (!extractor.advance()) break
        }
        return showing
    }

    /** Every frame's time, in microseconds, in the order they show; empty where there's no video. */
    fun all(): LongArray {
        if (!hasVideo) return LongArray(0)
        extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val times = ArrayList<Long>()
        while (true) {
            val sampleUs = extractor.sampleTime
            if (sampleUs < 0) break
            times += sampleUs
            if (!extractor.advance()) break
        }
        return times.toLongArray().apply { sort() }
    }

    override fun close() {
        extractor.release()
    }

    private companion object {
        /** How many frames past the time are read: more than any encoder reorders. */
        const val REORDER_DEPTH = 16
    }
}

/** The time of the frame showing at [timeUs], in these sorted frame times: the latest at or before it. */
internal fun LongArray.showingAt(timeUs: Long): Long? {
    var low = 0
    var high = size - 1
    var found: Long? = null
    while (low <= high) {
        val middle = (low + high) ushr 1
        if (this[middle] <= timeUs) {
            found = this[middle]
            low = middle + 1
        } else {
            high = middle - 1
        }
    }
    return found
}
