package com.xlythe.camera.compose

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeSource

/**
 * What writes a test camera's pictures and recordings on a platform, with its own encoders:
 * frames come in as BGRA, rows of four bytes a pixel with no padding.
 */
internal interface SyntheticMedia {
    /** The formats [encodePicture] writes. */
    val pictureFormats: Set<PictureFormat>

    /** What [startVideo] writes. */
    val videoType: MimeType

    /** The [width] by [height] picture in [bgra], encoded as [format], one of [pictureFormats]. */
    fun encodePicture(bgra: ByteArray, width: Int, height: Int, format: PictureFormat): ByteArray

    /**
     * Starts a silent video at [path] of [width] by [height] frames, both even, at [frameRate] a
     * second, which says it was recorded at [location], where there is one. Throws where the
     * platform can't.
     */
    fun startVideo(
        path: String,
        width: Int,
        height: Int,
        frameRate: Int,
        location: GeoLocation?,
    ): SyntheticVideo
}

/** A video a test camera is writing, which one thread at a time appends to. */
internal interface SyntheticVideo {
    /** Appends the frame in [bgra], shown [ptsNanos] after the video's start. */
    fun append(bgra: ByteArray, ptsNanos: Long)

    /** Completes the file and says whether it holds a playable video. */
    suspend fun finish(): Boolean

    /** Stops writing, leaving the file for the caller to delete. */
    fun abandon()
}

/**
 * The test pattern each test camera films, [WIDTH] by [HEIGHT] at [FRAME_RATE] a second: eight
 * colour bars, white to black, that scroll sideways [SPEED] pixels a frame, leftwards on the back
 * camera and, at three quarters' brightness, rightwards on the front one. A frame is a function of
 * its number alone, so the preview draws it and every capture fills its pixels the same.
 */
internal object TestPattern {
    /** The frames' width. */
    const val WIDTH = 640

    /** The frames' height. */
    const val HEIGHT = 480

    /** Frames a second. */
    const val FRAME_RATE = 30

    /** Pixels the bars scroll each frame. */
    private const val SPEED = 4

    /** The bars' colours, left to right, as 0xRRGGBB at full brightness. */
    private val BARS = intArrayOf(
        0xFFFFFF, 0xFFFF00, 0x00FFFF, 0x00FF00, 0xFF00FF, 0xFF0000, 0x0000FF, 0x000000)

    /** Each bar's width. */
    private const val BAR = WIDTH / 8

    /** How far frame [index]'s bars have scrolled, from 0 to [WIDTH]: leftwards on the back. */
    private fun scroll(facing: CameraFacing, index: Long): Int {
        val moved = ((index * SPEED) % WIDTH).toInt()
        return if (facing == CameraFacing.FRONT) (WIDTH - moved) % WIDTH else moved
    }

    /** The colour, as 0xRRGGBB, of column [x] of a frame scrolled [scroll] pixels. */
    private fun colour(facing: CameraFacing, x: Int, scroll: Int): Int {
        val full = BARS[((x + scroll) % WIDTH) / BAR]
        if (facing != CameraFacing.FRONT) return full
        val r = (full shr 16 and 0xFF) * 3 / 4
        val g = (full shr 8 and 0xFF) * 3 / 4
        val b = (full and 0xFF) * 3 / 4
        return (r shl 16) or (g shl 8) or b
    }

    /**
     * Frame [index]'s pixels within [region], in frame pixels, as BGRA rows from its top left,
     * mirrored left to right where [mirrored] says, as a front camera's preview shows them.
     */
    fun pixels(facing: CameraFacing, index: Long, region: IntRegion, mirrored: Boolean): ByteArray {
        val out = ByteArray(region.width * region.height * 4)
        val scroll = scroll(facing, index)
        // One row, then copied down: the bars are the same all the way down.
        for (column in 0 until region.width) {
            val x = if (mirrored) region.right - 1 - column else region.left + column
            val rgb = colour(facing, x, scroll)
            val at = column * 4
            out[at] = (rgb and 0xFF).toByte()
            out[at + 1] = (rgb shr 8 and 0xFF).toByte()
            out[at + 2] = (rgb shr 16 and 0xFF).toByte()
            out[at + 3] = 0xFF.toByte()
        }
        val row = region.width * 4
        for (y in 1 until region.height) out.copyInto(out, y * row, 0, row)
        return out
    }

    /** Draws frame [index] in frame pixels, from (0, 0) to ([WIDTH], [HEIGHT]). */
    fun DrawScope.drawFrame(facing: CameraFacing, index: Long) {
        val scroll = scroll(facing, index)
        clipRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat()) {
            for (bar in BARS.indices) {
                val rgb = colour(facing, bar * BAR, 0)
                val color = Color(0xFF000000.toInt() or rgb)
                // Each bar where it lands, and again a frame's width on where it wraps round.
                for (left in listOf(bar * BAR - scroll, bar * BAR - scroll + WIDTH)) {
                    drawRect(color, Offset(left.toFloat(), 0f), Size(BAR.toFloat(), HEIGHT.toFloat()))
                }
            }
        }
    }
}

/** A region of a frame, in whole pixels. */
internal data class IntRegion(
    /** Its left edge. */
    val left: Int,
    /** Its top edge. */
    val top: Int,
    /** Its right edge, past its last column. */
    val right: Int,
    /** Its bottom edge, past its last row. */
    val bottom: Int,
) {
    /** Pixels across. */
    val width: Int get() = right - left

    /** Pixels down. */
    val height: Int get() = bottom - top

    companion object {
        /**
         * The pixels of a [width] by [height] frame that [fraction] covers, in frame coordinates,
         * or the whole frame for null, made even both ways, as a video encoder takes.
         */
        fun of(fraction: Rect?, width: Int, height: Int): IntRegion {
            val area = fraction ?: Rect(0f, 0f, 1f, 1f)
            val left = (area.left * width).roundToInt().coerceIn(0, width - 2)
            val top = (area.top * height).roundToInt().coerceIn(0, height - 2)
            val across = ((area.width * width).roundToInt() and 1.inv()).coerceIn(2, width - left)
            val down = ((area.height * height).roundToInt() and 1.inv()).coerceIn(2, height - top)
            return IntRegion(left, top, left + (across and 1.inv()), top + (down and 1.inv()))
        }
    }
}

/**
 * Test cameras whose frames this library makes itself, for platforms whose own capture pipeline
 * needs a real camera underneath: a back camera and a front one, each streaming [TestPattern]
 * live to the viewfinder, to analysis, and into pictures and recordings that [media] writes.
 * Nothing to ask for, so every permission is granted.
 */
internal class SyntheticCameraProvider(
    /** Writes the pictures and recordings. */
    private val media: SyntheticMedia,
    /** The system's shared library, for [MediaDestination.Library]. */
    override val library: MediaLibrary?,
    /** Where frames are made and captures written. */
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CameraProvider, AutoCloseable {
    /** Runs every open camera's frames, until [close]. */
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    override val cameras: StateFlow<List<CameraInfo>> = MutableStateFlow(listOf(BACK, FRONT))

    /** Granted, and never changing. */
    private val granted = MutableStateFlow(PermissionStatus.GRANTED)

    override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> = granted

    override fun open(camera: CameraInfo, format: CameraFormat?, callback: CameraCallback): PendingOpen {
        val listed = cameras.value.firstOrNull { it.id == camera.id }
        when {
            listed == null -> callback.onFailed(CameraFailure.NotFound)
            format != null && format != FORMAT -> callback.onFailed(CameraFailure.UnsupportedFormat)
            else -> {
                val opened = SyntheticCamera(listed.facing, media, scope)
                callback.onOpened(opened, FORMAT, capabilities())
            }
        }
        // Opened at once, so there's nothing left to give up.
        return PendingOpen {}
    }

    /** What a test camera does: it captures, and has nothing of a lens's to set. */
    private fun capabilities() = CameraCapabilities(
        photo = Capability.Supported(Unit),
        video = Capability.Supported(Unit),
        // No microphone to record from.
        audio = Capability.Unsupported,
        zoomRatio = Capability.Unsupported,
        exposureCompensation = Capability.Unsupported,
        snapshot = Capability.Supported(Unit),
        pause = Capability.Supported(Unit),
        burst = Capability.Supported(Unit),
        flash = Capability.Unsupported,
        focusPoint = Capability.Unsupported,
        meteringPoint = Capability.Unsupported,
        focusLock = Capability.Unsupported,
        exposureLock = Capability.Unsupported,
        torch = Capability.Unsupported,
        lensSelection = Capability.Unsupported,
        pictureFormats = PictureFormat.entries.associateWith {
            if (it in media.pictureFormats) Capability.Supported(Unit) else Capability.Unsupported
        },
        iso = Capability.Unsupported,
        exposureTime = Capability.Unsupported,
        focusDistance = Capability.Unsupported,
        colorTemperature = Capability.Unsupported,
        exposureBracket = Capability.Unsupported,
    )

    /** Stops every open camera's frames. */
    override fun close() {
        scope.cancel()
    }

    companion object {
        /** The one format each streams. */
        val FORMAT = CameraFormat(
            Resolution(TestPattern.WIDTH, TestPattern.HEIGHT),
            listOf(TestPattern.FRAME_RATE.toFloat()..TestPattern.FRAME_RATE.toFloat()))

        /** The back test camera. */
        val BACK = CameraInfo(
            CameraId("test-back"), CameraFacing.BACK, null, listOf(CameraLens(1f)), listOf(FORMAT))

        /** The front test camera. */
        val FRONT = CameraInfo(
            CameraId("test-front"), CameraFacing.FRONT, null, listOf(CameraLens(1f)), listOf(FORMAT))
    }
}

/** One frame a test camera made: its number, and when, on the monotonic clock. */
private class Tick(
    /** Its number, from 0 as the camera opened. */
    val index: Long,
    /** When it was made, in nanoseconds on [TimeSource.Monotonic] from the camera's opening. */
    val timestampNanos: Long,
)

/** An open test camera: its frames, its preview, its analysis and its captures. */
internal class SyntheticCamera(
    /** Which way it faces, which picks its pattern and mirrors a front camera's preview. */
    private val facing: CameraFacing,
    /** Writes its pictures and recordings. */
    private val media: SyntheticMedia,
    /** Where its frames are made. */
    private val scope: CoroutineScope,
) : OpenedCamera, CameraPreview, FrameSource, CameraCapture {
    /** Whether its preview, and so its captures, are mirrored. */
    private val mirrored = mirrorsPreview(facing)

    /** The newest frame, or null before the first. */
    private val ticks = MutableStateFlow<Tick?>(null)

    /** When it opened. */
    private val opened = TimeSource.Monotonic.markNow()

    /** Makes a frame every [TestPattern.FRAME_RATE]th of a second, until closed. */
    private val clock: Job = scope.launch {
        val period = 1_000_000_000L / TestPattern.FRAME_RATE
        var index = 0L
        while (isActive) {
            val due = index * period
            val wait = due - opened.elapsedNow().inWholeNanoseconds
            if (wait > 0) delay(wait.nanoseconds)
            ticks.value = Tick(index, opened.elapsedNow().inWholeNanoseconds)
            index++
        }
    }

    /** The part of the frame the viewfinder shows, which captures keep to; all of it until shown. */
    @Volatile
    internal var visibleFrame: Rect? = null

    override val preview: CameraPreview get() = this

    override val frames: FrameSource get() = this

    override val capture: CameraCapture get() = this

    override val geometry: StateFlow<PreviewGeometry?> =
        MutableStateFlow(
            PreviewGeometry(Resolution(TestPattern.WIDTH, TestPattern.HEIGHT), 0, mirrored),
        ).asStateFlow()

    @Composable
    override fun Content(transform: PreviewTransform?, modifier: Modifier) {
        SideEffect { visibleFrame = transform?.visibleFrame }
        val tick by ticks.collectAsState()
        Spacer(
            modifier.drawBehind {
                val placement = transform ?: return@drawBehind
                val index = tick?.index ?: return@drawBehind
                withTransform({ transform(placement.bufferToView.toMatrix()) }) {
                    with(TestPattern) { drawFrame(facing, index) }
                }
            },
        )
    }

    override fun start(options: FrameOptions, sink: FrameSink): AutoCloseable {
        val reshaper = FrameReshaper(options)
        val whole = IntRegion(0, 0, TestPattern.WIDTH, TestPattern.HEIGHT)
        val job = scope.launch {
            // The newest frame each time, so a slow analyzer skips frames rather than queueing.
            var last = -1L
            ticks.filterNotNull().collect { tick ->
                val pixels = TestPattern.pixels(facing, tick.index, whole, mirrored = false)
                val frame = reshaper.reshape(
                    FrameFormat.BGRA_8888,
                    listOf(PlaneBytes(pixels, 0, TestPattern.WIDTH * 4, 4)),
                    TestPattern.WIDTH, TestPattern.HEIGHT, 0, mirrored, tick.timestampNanos,
                    details = FrameDetails(sequence = tick.index))
                frame.droppedFrames = if (last < 0) 0 else (tick.index - last - 1).toInt()
                last = tick.index
                try {
                    sink.onFrame(frame)
                } finally {
                    frame.invalidate()
                }
            }
        }
        return AutoCloseable { job.cancel() }
    }

    override val videoType: MimeType get() = media.videoType

    /** The region captures take, as the viewfinder shows it now. */
    private fun shownRegion(): IntRegion =
        IntRegion.of(visibleFrame, TestPattern.WIDTH, TestPattern.HEIGHT)

    override suspend fun takePicture(
        path: String,
        options: PictureOptions,
        format: PictureFormat,
    ): MediaOrientation {
        if (format !in media.pictureFormats) throw CaptureException(CaptureFailure.Unsupported)
        val tick = ticks.filterNotNull().first()
        val region = shownRegion()
        val bytes = withContext(Dispatchers.Default) {
            val pixels = TestPattern.pixels(facing, tick.index, region, mirrored)
            val encoded = media.encodePicture(pixels, region.width, region.height, format)
            // Where the app gives the place: a test camera has no device's place of its own.
            val place = (options.location as? CaptureLocation.Given)?.location
            if (place == null) encoded else ExifBlock.withExif(encoded, ExifBlock.empty().located(place))
        }
        write(path, bytes)
        return MediaOrientation.NORMAL
    }

    override fun takeBurst(
        directory: String,
        count: Int,
        options: PictureOptions,
        format: PictureFormat,
    ): Flow<BurstPicture> = flow {
        val extension = format.mimeType.extension
        for (shot in 0 until count) {
            val path = "$directory/burst-$shot.$extension"
            emit(BurstPicture(path, takePicture(path, options, format)))
            delay(BURST_GAP_MILLIS)
        }
    }

    override suspend fun startRecording(path: String, options: RecordingOptions): PlatformRecording {
        val region = shownRegion()
        val video = try {
            media.startVideo(
                path, region.width, region.height, TestPattern.FRAME_RATE,
                (options.location as? CaptureLocation.Given)?.location,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
        }
        return SyntheticRecording(path, region, video, options)
    }

    override fun close() {
        clock.cancel()
        recording?.stop()
    }

    /** The recording under way, which closing the camera ends. */
    @Volatile
    private var recording: SyntheticRecording? = null

    /** Writes [bytes] as a new file at [path]. */
    private suspend fun write(path: String, bytes: ByteArray) {
        try {
            withContext(Dispatchers.Default) {
                FileSystem.SYSTEM.write(path.toPath(), mustCreate = true) { write(bytes) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
        }
    }

    /** One recording of the frames from its start, held to [options]' limits. */
    private inner class SyntheticRecording(
        /** Its file. */
        private val path: String,
        /** The part of each frame it takes. */
        private val region: IntRegion,
        /** Where its frames go. */
        private val video: SyntheticVideo,
        /** Its limits. */
        private val options: RecordingOptions,
    ) : PlatformRecording {
        /** Whether it's paused. */
        @Volatile
        private var paused = false

        /** Whether [stop] has been asked for. */
        private val stopping = MutableStateFlow(false)

        /** The frames recorded so far. */
        @Volatile
        private var frames = 0

        /** Takes frames until stopped, then completes the file. */
        private val writing = scope.launch {
            var first: Long? = null
            var pausedNanos = 0L
            var pausedAt: Long? = null
            ticks.filterNotNull().takeWhile { !stopping.value }.collect { tick ->
                if (paused) {
                    if (pausedAt == null) pausedAt = tick.timestampNanos
                    return@collect
                }
                pausedAt?.let {
                    pausedNanos += tick.timestampNanos - it
                    pausedAt = null
                }
                val start = first ?: tick.timestampNanos.also { first = it }
                val pts = tick.timestampNanos - start - pausedNanos
                val limit = options.maxDuration?.inWholeNanoseconds
                if (limit != null && pts >= limit) {
                    stopping.value = true
                    return@collect
                }
                video.append(TestPattern.pixels(facing, tick.index, region, mirrored), pts)
                frames++
                val maxBytes = options.maxBytes
                if (maxBytes != null && (FileSystem.SYSTEM.metadataOrNull(path.toPath())?.size ?: 0) >= maxBytes) {
                    stopping.value = true
                }
            }
        }

        init {
            recording = this
            // Stops the collector at the next frame once asked, even while the clock waits.
            scope.launch {
                stopping.first { it }
                writing.cancel()
            }
        }

        override suspend fun pause() {
            paused = true
        }

        override suspend fun resume() {
            paused = false
        }

        override fun stop() {
            stopping.value = true
        }

        override suspend fun finished(): MediaOrientation {
            try {
                writing.join()
            } catch (e: CancellationException) {
                stop()
                withContext(NonCancellable + Dispatchers.Default) {
                    writing.join()
                    video.abandon()
                    runCatching { FileSystem.SYSTEM.delete(path.toPath()) }
                }
                throw e
            }
            if (recording === this) recording = null
            val complete = withContext(NonCancellable + Dispatchers.Default) {
                frames > 0 && video.finish()
            }
            if (!complete) {
                runCatching { FileSystem.SYSTEM.delete(path.toPath()) }
                throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError))
            }
            return MediaOrientation.NORMAL
        }
    }

    private companion object {
        /** How long a burst waits between pictures: a frame's time. */
        const val BURST_GAP_MILLIS = 1_000L / TestPattern.FRAME_RATE
    }
}
